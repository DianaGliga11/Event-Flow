package com.eventflow.eventflow.purchase;

import com.eventflow.eventflow.database.MySqlConnection;
import com.eventflow.eventflow.database.PostgresConnection;
import com.eventflow.eventflow.transaction.*;
import org.springframework.stereotype.Component;

import javax.sql.XAConnection;
import java.math.BigDecimal;
import java.sql.*;
import java.util.concurrent.atomic.AtomicReference;

@Component
public class TransactionCoordinator {
    private final PostgresConnection postgresConnection;
    private final MySqlConnection mySqlConnection;

    private final TransactionManager transactionManager;
    private final LockManager lockManager;
    private final UndoLog undoLog;

    private final XaConnectionProvider xaConnectionProvider;
    private final TwoPhaseCommitCoordinator twoPhaseCommitCoordinator;

    public TransactionCoordinator(
            PostgresConnection postgresConnection,
            MySqlConnection mySqlConnection,
            TransactionManager transactionManager,
            LockManager lockManager,
            UndoLog undoLog,
            XaConnectionProvider xaConnectionProvider,
            TwoPhaseCommitCoordinator twoPhaseCommitCoordinator
    ) {
        this.postgresConnection = postgresConnection;
        this.mySqlConnection = mySqlConnection;
        this.transactionManager = transactionManager;
        this.lockManager = lockManager;
        this.undoLog = undoLog;
        this.xaConnectionProvider = xaConnectionProvider;
        this.twoPhaseCommitCoordinator = twoPhaseCommitCoordinator;
    }


    public PurchaseResult purchaseTicket(PurchaseRequest request) {

        // 1. Start application-level transaction
        Transaction transaction = transactionManager.beginTransaction();
        long transactionId = transaction.getId();

        try {

            // 2. Acquire application-level locks
            lockManager.acquireLock(
                    transaction,
                    new LockResource("events",
                            String.valueOf(request.eventId())),
                    LockType.READ
            );

            lockManager.acquireLock(
                    transaction,
                    new LockResource("customers",
                            String.valueOf(request.customerId())),
                    LockType.READ
            );

            lockManager.acquireLock(
                    transaction,
                    new LockResource("seats",
                            String.valueOf(request.seatId())),
                    LockType.WRITE
            );

            XAConnection postgresXA =
                    xaConnectionProvider.openPostgresConnection();

            XAConnection mysqlXA;

            try {
                mysqlXA = xaConnectionProvider.openMysqlConnection();

            } catch (Exception exception) {

                try {
                    postgresXA.close();
                } catch (Exception closeException) {
                    exception.addSuppressed(closeException);
                }

                throw exception;
            }
            // 4. Create unique Xids for both database branches
            SimpleXid postgresXid =
                    new SimpleXid(transactionId, "postgres");

            SimpleXid mysqlXid =
                    new SimpleXid(transactionId, "mysql");

            // 5. Create distributed transaction
            DistributedTransaction distributedTransaction =
                    new DistributedTransaction(
                            transactionId,
                            postgresXA,
                            mysqlXA,
                            postgresXid,
                            mysqlXid
                    );

            AtomicReference<PurchaseResult> purchaseResult =
                    new AtomicReference<>();

            twoPhaseCommitCoordinator.execute(
                    distributedTransaction,
                    (postgres, mysql) -> {

                        validateEvent(postgres, request.eventId());

                        validateCustomer(mysql, request.customerId());

                        BigDecimal amount = getAvailableSeatPrice(
                                postgres,
                                request.eventId(),
                                request.seatId()
                        );

                        long orderId = createOrder(
                                mysql,
                                request.customerId(),
                                amount
                        );

                        // 8. MySQL: Create payment
                        long paymentId = createPayment(
                                mysql,
                                orderId,
                                amount
                        );

                        // 9. MySQL: Confirm order
                        confirmOrder(mysql, orderId);

                        // 10. PostgreSQL: Mark seat as sold
                        updateSeatStatus(postgres, request.eventId(), request.seatId());
                        // 11. PostgreSQL: Create ticket
                        long ticketId = createTicket(
                                postgres,
                                request.eventId(),
                                request.seatId(),
                                orderId
                        );

                        // Prepare the result
                        purchaseResult.set(
                                new PurchaseResult(
                                        orderId,
                                        paymentId,
                                        ticketId,
                                        amount,
                                        "confirmed"
                                )
                        );
                    }
            );

            // 12. XA transaction completed successfully.
            // Finalize application-level transaction.
            transactionManager.commitTransaction(transactionId);

            System.out.println(
                    "[PURCHASE] Ticket purchased successfully. "
                    + "Transaction ID: " + transactionId
            );

            return purchaseResult.get();

        } catch (Exception e) {

            System.err.println(
                    "[PURCHASE] Transaction failed: " + e.getMessage()
            );

            // A COMMIT decision may already have been persisted.
            // Such a transaction must NOT be aborted.
            if (e instanceof TwoPhaseCommitException
                && ((TwoPhaseCommitException) e).isInDoubt()) {

                System.err.println(
                        "[PURCHASE] Transaction " + transactionId
                        + " requires XA recovery."
                );

                throw new IllegalStateException(
                        "Purchase outcome is uncertain. "
                        + "The distributed transaction requires recovery.",
                        e
                );
            }

            // Abort only if the transaction has not been committed
            // and is still active.
            if (transaction.isActive()) {
                try {
                    transactionManager.abortTransaction(transactionId);

                } catch (Exception rollbackException) {
                    e.addSuppressed(rollbackException);

                    System.err.println(
                            "[PURCHASE] Application rollback failed: "
                            + rollbackException.getMessage()
                    );
                }
            }

            throw new IllegalStateException(
                    "Ticket purchase failed.",
                    e
            );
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

    private long createOrder(
            Connection connection, long customerId, BigDecimal amount
    ) throws SQLException {

        String sql = """
                INSERT INTO ticket_orders
                (customer_id, total_amount, status)
                VALUES (?, ?, 'pending')
                """;

        try (PreparedStatement statement = connection.prepareStatement(
                sql, Statement.RETURN_GENERATED_KEYS)) {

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
        try (PreparedStatement statement =
                     connection.prepareStatement(sql, Statement.RETURN_GENERATED_KEYS)) {   // <- flagul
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
                and status = 'pending'
                """;

        try (PreparedStatement statement = connection.prepareStatement(sql)) {
            statement.setLong(1, orderId);

            if (statement.executeUpdate() != 1) {
                throw new SQLException("Could not confirm order");
            }
        }
    }

    private void updateSeatStatus(
            Connection connection,
            long eventId,
            long seatId
    ) throws SQLException {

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
                throw new SQLException(
                        "Could not reserve seat " + seatId +
                        ", rows affected = " + rows
                );
            }
        }
    }

    private long createTicket(Connection connection, long eventId, long seatId, long orderId) throws SQLException {
        String sql = """
                INSERT INTO tickets (event_id, seat_id, order_id, status)
                VALUES (?, ?, ?, 'active')
                """;
        try (PreparedStatement statement =
                     connection.prepareStatement(sql, new String[]{"ticket_id"})) {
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
            statement.setLong(1, id);
            statement.executeUpdate();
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
            statement.setLong(1, seatId);
            statement.executeUpdate();
        }
    }
}
