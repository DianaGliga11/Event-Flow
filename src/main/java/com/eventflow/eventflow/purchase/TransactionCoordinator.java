package com.eventflow.eventflow.purchase;

import com.eventflow.eventflow.database.MySqlConnection;
import com.eventflow.eventflow.database.PostgresConnection;
import com.eventflow.eventflow.transaction.*;
import org.springframework.stereotype.Component;

import java.math.BigDecimal;
import java.sql.*;
import java.util.ArrayDeque;
import java.util.Deque;
import java.util.List;

@Component
public class TransactionCoordinator {

    private final PostgresConnection postgresConnectionProvider;
    private final MySqlConnection mySqlConnectionProvider;

    private final TransactionManager transactionManager;
    private final LockManager lockManager;

    public TransactionCoordinator(
            PostgresConnection postgresConnectionProvider,
            MySqlConnection mySqlConnectionProvider,
            TransactionManager transactionManager,
            LockManager lockManager
    ) {
        this.postgresConnectionProvider = postgresConnectionProvider;
        this.mySqlConnectionProvider = mySqlConnectionProvider;
        this.transactionManager = transactionManager;
        this.lockManager = lockManager;
    }

    public PurchaseResult purchaseTicket(PurchaseRequest request) {
        Transaction transaction = transactionManager.beginTransaction();
        long transactionId = transaction.getId();

        Deque<CompensationAction> compensationStack = new ArrayDeque<>();

        try (
                Connection postgres = postgresConnectionProvider.getConnection();
                Connection mysql = mySqlConnectionProvider.getConnection()
        ) {
            postgres.setAutoCommit(true);
            mysql.setAutoCommit(true);

            lockManager.acquireLock(
                    transaction,
                    new LockResource("events", String.valueOf(request.eventId())),
                    LockType.READ
            );

            lockManager.acquireLock(
                    transaction,
                    new LockResource("customers", String.valueOf(request.customerId())),
                    LockType.READ
            );

            lockManager.acquireLock(
                    transaction,
                    new LockResource("seats", String.valueOf(request.seatId())),
                    LockType.WRITE
            );

            validateEvent(postgres, request.eventId());
            validateCustomer(mysql, request.customerId());
            BigDecimal amount = getAvailableSeatPrice(
                    postgres,
                    request.eventId(),
                    request.seatId()
            );

            long orderId = createOrder(mysql, request.customerId(), amount);
            compensationStack.push(() ->
                    deleteById(
                            mySqlConnectionProvider,
                            "DELETE FROM ticket_orders WHERE order_id = ?",
                            orderId
                    )
            );

            long paymentId = createPayment(mysql, orderId, amount);
            compensationStack.push(() ->
                    deleteById(
                            mySqlConnectionProvider,
                            "DELETE FROM payments WHERE payment_id = ?",
                            paymentId
                    )
            );

            confirmOrder(mysql, orderId);
            compensationStack.push(() ->
                    revertOrderToPending(mySqlConnectionProvider, orderId)
            );

            updateSeatStatus(postgres, request.eventId(), request.seatId());
            compensationStack.push(() ->
                    restoreSeat(postgresConnectionProvider, request.seatId())
            );

            long ticketId = createTicket(
                    postgres,
                    request.eventId(),
                    request.seatId(),
                    orderId
            );
            compensationStack.push(() ->
                    deleteById(
                            postgresConnectionProvider,
                            "DELETE FROM tickets WHERE ticket_id = ?",
                            ticketId
                    )
            );

            transactionManager.commitTransaction(transactionId);

            System.out.println(
                    "[PURCHASE] Ticket purchased successfully. Transaction ID: " + transactionId
            );

            return new PurchaseResult(orderId, paymentId, ticketId, amount, "confirmed");

        } catch (Exception e) {
            System.err.println("[PURCHASE] Transaction " + transactionId + " failed: " + e.getMessage());

            runCompensations(transactionId, compensationStack, e);

            if (transaction.isActive()) {
                try {
                    transactionManager.abortTransaction(transactionId);
                } catch (Exception abortEx) {
                    e.addSuppressed(abortEx);
                }
            }

            throw new IllegalStateException("Ticket purchase failed.", e);

        } finally {
            lockManager.releaseAllLocks(transaction);
        }
    }

    private void runCompensations(long transactionId, Deque<CompensationAction> stack, Exception originalException) {
        if (stack.isEmpty()) {
            return;
        }
        System.out.println("[ROLLBACK] Running " + stack.size()
                           + " compensating actions for transaction " + transactionId);

        while (!stack.isEmpty()) {
            CompensationAction action = stack.pop();
            try {
                action.compensate();
            } catch (Exception compEx) {
                originalException.addSuppressed(compEx);
                System.err.println("[ROLLBACK] Compensation failed for tx "
                                   + transactionId + ": " + compEx.getMessage());
            }
        }
    }

    private void validateEvent(Connection connection, long eventId) throws SQLException {
        String sql = """
                SELECT status
                FROM events
                WHERE event_id = ?
                """;
        try (PreparedStatement statement = connection.prepareStatement(sql)) {
            statement.setLong(1, eventId);
            try (ResultSet resultSet = statement.executeQuery()) {
                if (!resultSet.next()) {
                    throw new IllegalArgumentException("Event not found");
                }
                if (!"active".equals(resultSet.getString("status"))) {
                    throw new IllegalStateException("Event not active");
                }
            }
        }
    }

    private void validateCustomer(Connection connection, long customerId) throws SQLException {
        String sql = """
                SELECT customer_id
                FROM customers
                WHERE customer_id = ?
                """;
        try (PreparedStatement statement = connection.prepareStatement(sql)) {
            statement.setLong(1, customerId);
            try (ResultSet resultSet = statement.executeQuery()) {
                if (!resultSet.next()) {
                    throw new IllegalArgumentException("Customer not found");
                }
            }
        }
    }

    private BigDecimal getAvailableSeatPrice(Connection connection, long eventId, long seatId) throws SQLException {
        String sql = """
                SELECT price
                FROM seats
                WHERE seat_id = ?
                AND event_id = ?
                AND status = 'available'
                """;
        try (PreparedStatement statement = connection.prepareStatement(sql)) {
            statement.setLong(1, seatId);
            statement.setLong(2, eventId);
            try (ResultSet resultSet = statement.executeQuery()) {
                if (!resultSet.next()) {
                    throw new IllegalArgumentException("Seat is not available for this event");
                }
                return resultSet.getBigDecimal("price");
            }
        }
    }

    private long createOrder(Connection connection, long customerId, BigDecimal amount) throws SQLException {
        String sql = """
                INSERT INTO ticket_orders (customer_id, total_amount, status)
                VALUES (?, ?, 'pending')
                """;
        try (PreparedStatement statement = connection.prepareStatement(sql, Statement.RETURN_GENERATED_KEYS)) {
            statement.setLong(1, customerId);
            statement.setBigDecimal(2, amount);
            statement.executeUpdate();
            long orderId = getGeneratedId(statement);
            System.out.println("[PURCHASE] Generated order ID: " + orderId);
            return orderId;
        }
    }

    private long createPayment(Connection connection, long orderId, BigDecimal amount) throws SQLException {
        String sql = """
                INSERT INTO payments (order_id, amount, status)
                VALUES (?, ?, 'completed')
                """;
        try (PreparedStatement statement = connection.prepareStatement(sql, Statement.RETURN_GENERATED_KEYS)) {
            statement.setLong(1, orderId);
            statement.setBigDecimal(2, amount);
            statement.executeUpdate();
            return getGeneratedId(statement);
        }
    }

    private void confirmOrder(Connection connection, long orderId) throws SQLException {
        String sql = """
                UPDATE ticket_orders
                SET status = 'confirmed'
                WHERE order_id = ?
                AND status = 'pending'
                """;
        try (PreparedStatement statement = connection.prepareStatement(sql)) {
            statement.setLong(1, orderId);
            if (statement.executeUpdate() != 1) {
                throw new SQLException("Could not confirm order");
            }
        }
    }

    private void updateSeatStatus(Connection connection, long eventId, long seatId) throws SQLException {
        String sql = """
                UPDATE seats
                SET status = 'sold'
                WHERE seat_id = ?
                AND event_id = ?
                AND status = 'available'
                """;
        try (PreparedStatement statement = connection.prepareStatement(sql)) {
            statement.setLong(1, seatId);
            statement.setLong(2, eventId);
            int rows = statement.executeUpdate();
            if (rows != 1) {
                throw new SQLException("Could not reserve seat " + seatId + ", rows affected = " + rows);
            }
        }
    }

    private long createTicket(Connection connection, long eventId, long seatId, long orderId) throws SQLException {
        String sql = """
                INSERT INTO tickets (event_id, seat_id, order_id, status)
                VALUES (?, ?, ?, 'active')
                """;
        try (PreparedStatement statement = connection.prepareStatement(sql, new String[]{"ticket_id"})) {
            statement.setLong(1, eventId);
            statement.setLong(2, seatId);
            statement.setLong(3, orderId);
            statement.executeUpdate();
            return getGeneratedId(statement);
        }
    }

    private long getGeneratedId(PreparedStatement statement) throws SQLException {
        try (ResultSet resultSet = statement.getGeneratedKeys()) {
            if (resultSet.next()) {
                return resultSet.getLong(1);
            }
            throw new SQLException("No generated ID returned.");
        }
    }

    public MultiPurchaseResult purchaseMultipleTickets(MultiPurchaseRequest request) {
        if (request.seatIds() == null || request.seatIds().isEmpty()) {
            throw new IllegalArgumentException("seatIds must not be empty");
        }

        List<Long> sortedSeatIds = request.seatIds().stream()
                .distinct()
                .sorted()
                .toList();

        Transaction transaction = transactionManager.beginTransaction();
        long transactionId = transaction.getId();
        Deque<CompensationAction> compensationStack = new ArrayDeque<>();

        try (
                Connection postgres = postgresConnectionProvider.getConnection();
                Connection mysql = mySqlConnectionProvider.getConnection()
        ) {
            postgres.setAutoCommit(true);
            mysql.setAutoCommit(true);

            lockManager.acquireLock(transaction, new LockResource("events", String.valueOf(request.eventId())), LockType.READ);
            lockManager.acquireLock(transaction, new LockResource("customers", String.valueOf(request.customerId())), LockType.READ);

            for (Long seatId : sortedSeatIds) {
                lockManager.acquireLock(transaction, new LockResource("seats", String.valueOf(seatId)), LockType.WRITE);
            }

            validateEvent(postgres, request.eventId());
            validateCustomer(mysql, request.customerId());

            BigDecimal totalAmount = BigDecimal.ZERO;
            for (Long seatId : sortedSeatIds) {
                totalAmount = totalAmount.add(getAvailableSeatPrice(postgres, request.eventId(), seatId));
            }

            long orderId = createOrder(mysql, request.customerId(), totalAmount);
            compensationStack.push(() ->
                    deleteById(mySqlConnectionProvider, "DELETE FROM ticket_orders WHERE order_id = ?", orderId));

            long paymentId = createPayment(mysql, orderId, totalAmount);
            compensationStack.push(() ->
                    deleteById(mySqlConnectionProvider, "DELETE FROM payments WHERE payment_id = ?", paymentId));

            confirmOrder(mysql, orderId);
            compensationStack.push(() ->
                    revertOrderToPending(mySqlConnectionProvider, orderId));

            List<Long> ticketIds = new java.util.ArrayList<>();
            for (Long seatId : sortedSeatIds) {
                updateSeatStatus(postgres, request.eventId(), seatId);
                compensationStack.push(() -> restoreSeat(postgresConnectionProvider, seatId));

                long ticketId = createTicket(postgres, request.eventId(), seatId, orderId);
                ticketIds.add(ticketId);
                compensationStack.push(() ->
                        deleteById(postgresConnectionProvider, "DELETE FROM tickets WHERE ticket_id = ?", ticketId));
            }

            transactionManager.commitTransaction(transactionId);
            System.out.println("[MULTI-PURCHASE] Success. Tx ID: " + transactionId + ", tickets: " + ticketIds);

            return new MultiPurchaseResult(orderId, paymentId, ticketIds, totalAmount, "confirmed");

        } catch (Exception e) {
            System.err.println("[MULTI-PURCHASE] Transaction " + transactionId + " failed: " + e.getMessage());
            runCompensations(transactionId, compensationStack, e);
            if (transaction.isActive()) {
                try {
                    transactionManager.abortTransaction(transactionId);
                } catch (Exception abortEx) {
                    e.addSuppressed(abortEx);
                }
            }
            throw new IllegalStateException("Multi-ticket purchase failed: " + e.getMessage(), e);
        } finally {
            lockManager.releaseAllLocks(transaction);
        }
    }

    private void deleteById(Object connectionProvider, String sql, long id) throws Exception {
        Connection connection;
        if (connectionProvider instanceof MySqlConnection provider) {
            connection = provider.getConnection();
        } else if (connectionProvider instanceof PostgresConnection provider) {
            connection = provider.getConnection();
        } else {
            throw new IllegalArgumentException("Unknown connection provider");
        }

        try (connection;
             PreparedStatement statement = connection.prepareStatement(sql)) {
            connection.setAutoCommit(true);
            statement.setLong(1, id);
            statement.executeUpdate();
            System.out.println("[COMPENSATE] Executed: " + sql + " (id=" + id + ")");
        }
    }

    private void revertOrderToPending(MySqlConnection provider, long orderId) throws SQLException {
        String sql = """
                UPDATE ticket_orders
                SET status = 'pending'
                WHERE order_id = ?
                """;
        try (Connection connection = provider.getConnection();
             PreparedStatement statement = connection.prepareStatement(sql)) {
            connection.setAutoCommit(true);
            statement.setLong(1, orderId);
            statement.executeUpdate();
            System.out.println("[COMPENSATE] Reverted order " + orderId + " to 'pending'");
        }
    }

    private void restoreSeat(PostgresConnection provider, long seatId) throws SQLException {
        String sql = """
                UPDATE seats
                SET status = 'available'
                WHERE seat_id = ?
                """;
        try (Connection connection = provider.getConnection();
             PreparedStatement statement = connection.prepareStatement(sql)) {
            connection.setAutoCommit(true);
            statement.setLong(1, seatId);
            statement.executeUpdate();
            System.out.println("[COMPENSATE] Restored seat " + seatId + " to 'available'");
        }
    }
}