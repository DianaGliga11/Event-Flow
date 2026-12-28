package com.eventflow.eventflow.purchase;

import com.eventflow.eventflow.database.MySqlConnection;
import com.eventflow.eventflow.database.PostgresConnection;
import com.eventflow.eventflow.transaction.*;
import org.springframework.stereotype.Component;

import java.math.BigDecimal;
import java.sql.*;
import java.util.*;

@Component
public class EventFlowOperationsService {

    private final PostgresConnection postgresProvider;
    private final MySqlConnection mysqlProvider;
    private final TransactionManager transactionManager;
    private final LockManager lockManager;

    public EventFlowOperationsService(
            PostgresConnection postgresProvider,
            MySqlConnection mysqlProvider,
            TransactionManager transactionManager,
            LockManager lockManager
    ) {
        this.postgresProvider = postgresProvider;
        this.mysqlProvider = mysqlProvider;
        this.transactionManager = transactionManager;
        this.lockManager = lockManager;
    }

    /**
     * Caz de utilizare 2: Anulare bilet (Postgres + MySQL)
     */
    public String cancelTicket(CancelTicketRequest req) {
        Transaction tx = transactionManager.beginTransaction();
        Deque<CompensationAction> compensations = new ArrayDeque<>();

        try (Connection pg = postgresProvider.getConnection();
             Connection my = mysqlProvider.getConnection()) {
            pg.setAutoCommit(true);
            my.setAutoCommit(true);

            lockManager.acquireLock(tx, new LockResource("tickets", String.valueOf(req.ticketId())), LockType.WRITE);
            lockManager.acquireLock(tx, new LockResource("seats", String.valueOf(req.seatId())), LockType.WRITE);
            lockManager.acquireLock(tx, new LockResource("ticket_orders", String.valueOf(req.orderId())), LockType.WRITE);

            // 1. UPDATE ticket -> 'cancelled'
            String oldTicketStatus = getString(pg, "SELECT status FROM tickets WHERE ticket_id = ?", req.ticketId());
            executeUpdate(pg, "UPDATE tickets SET status = 'cancelled' WHERE ticket_id = ?", req.ticketId());
            compensations.push(() -> executeUpdateWithNewConn(postgresProvider,
                    "UPDATE tickets SET status = ? WHERE ticket_id = ?", oldTicketStatus, req.ticketId()));

            // 2. UPDATE seat -> 'available'
            String oldSeatStatus = getString(pg, "SELECT status FROM seats WHERE seat_id = ?", req.seatId());
            executeUpdate(pg, "UPDATE seats SET status = 'available' WHERE seat_id = ?", req.seatId());
            compensations.push(() -> executeUpdateWithNewConn(postgresProvider,
                    "UPDATE seats SET status = ? WHERE seat_id = ?", oldSeatStatus, req.seatId()));

            // 3. UPDATE order -> 'cancelled'
            String oldOrderStatus = getString(my, "SELECT status FROM ticket_orders WHERE order_id = ?", req.orderId());
            executeUpdate(my, "UPDATE ticket_orders SET status = 'cancelled' WHERE order_id = ?", req.orderId());
            compensations.push(() -> executeUpdateWithNewConn(mysqlProvider,
                    "UPDATE ticket_orders SET status = ? WHERE order_id = ?", oldOrderStatus, req.orderId()));

            transactionManager.commitTransaction(tx.getId());
            return "Ticket " + req.ticketId() + " cancelled successfully.";
        } catch (Exception e) {
            runCompensations(tx.getId(), compensations, e);
            if (tx.isActive()) transactionManager.abortTransaction(tx.getId());
            throw new IllegalStateException("Cancel ticket failed: " + e.getMessage(), e);
        } finally {
            lockManager.releaseAllLocks(tx);
        }
    }

    /**
     * Caz de utilizare 3: Schimbare loc (Seat Swap)
     */
    public String swapSeat(SwapSeatRequest req) {
        Transaction tx = transactionManager.beginTransaction();
        Deque<CompensationAction> compensations = new ArrayDeque<>();

        try (Connection pg = postgresProvider.getConnection()) {
            pg.setAutoCommit(true);

            lockManager.acquireLock(tx, new LockResource("tickets", String.valueOf(req.ticketId())), LockType.WRITE);
            lockManager.acquireLock(tx, new LockResource("seats", String.valueOf(req.oldSeatId())), LockType.WRITE);
            lockManager.acquireLock(tx, new LockResource("seats", String.valueOf(req.newSeatId())), LockType.WRITE);

            String newSeatStatus = getString(pg, "SELECT status FROM seats WHERE seat_id = ?", req.newSeatId());
            if (!"available".equalsIgnoreCase(newSeatStatus)) {
                throw new IllegalStateException("New seat is not available: " + req.newSeatId());
            }

            // 1. Eliberează locul vechi
            executeUpdate(pg, "UPDATE seats SET status = 'available' WHERE seat_id = ?", req.oldSeatId());
            compensations.push(() -> executeUpdateWithNewConn(postgresProvider,
                    "UPDATE seats SET status = 'sold' WHERE seat_id = ?", req.oldSeatId()));

            // 2. Ocupă locul nou
            executeUpdate(pg, "UPDATE seats SET status = 'sold' WHERE seat_id = ?", req.newSeatId());
            compensations.push(() -> executeUpdateWithNewConn(postgresProvider,
                    "UPDATE seats SET status = 'available' WHERE seat_id = ?", req.newSeatId()));

            // 3. Actualizează biletul
            executeUpdate(pg, "UPDATE tickets SET seat_id = ? WHERE ticket_id = ?", req.newSeatId(), req.ticketId());
            compensations.push(() -> executeUpdateWithNewConn(postgresProvider,
                    "UPDATE tickets SET seat_id = ? WHERE ticket_id = ?", req.oldSeatId(), req.ticketId()));

            transactionManager.commitTransaction(tx.getId());
            return "Seat swapped from " + req.oldSeatId() + " to " + req.newSeatId();
        } catch (Exception e) {
            runCompensations(tx.getId(), compensations, e);
            if (tx.isActive()) transactionManager.abortTransaction(tx.getId());
            throw new IllegalStateException("Seat swap failed: " + e.getMessage(), e);
        } finally {
            lockManager.releaseAllLocks(tx);
        }
    }

    /**
     * Caz de utilizare 4: Transfer bilet către alt client (MySQL + Postgres)
     */
    public String transferTicket(TransferTicketRequest req) {
        Transaction tx = transactionManager.beginTransaction();
        Deque<CompensationAction> compensations = new ArrayDeque<>();

        try (Connection pg = postgresProvider.getConnection();
             Connection my = mysqlProvider.getConnection()) {
            pg.setAutoCommit(true);
            my.setAutoCommit(true);

            lockManager.acquireLock(tx, new LockResource("customers", String.valueOf(req.newCustomerId())), LockType.READ);
            lockManager.acquireLock(tx, new LockResource("ticket_orders", String.valueOf(req.orderId())), LockType.WRITE);
            lockManager.acquireLock(tx, new LockResource("tickets", String.valueOf(req.ticketId())), LockType.WRITE);

            // Verifică noul client
            getString(my, "SELECT customer_id FROM customers WHERE customer_id = ?", req.newCustomerId());

            long oldCustomerId = Long.parseLong(getString(my,
                    "SELECT customer_id FROM ticket_orders WHERE order_id = ?", req.orderId()));

            executeUpdate(my, "UPDATE ticket_orders SET customer_id = ? WHERE order_id = ?",
                    req.newCustomerId(), req.orderId());
            compensations.push(() -> executeUpdateWithNewConn(mysqlProvider,
                    "UPDATE ticket_orders SET customer_id = ? WHERE order_id = ?", oldCustomerId, req.orderId()));

            executeUpdate(pg, "UPDATE tickets SET status = 'transferred' WHERE ticket_id = ?", req.ticketId());
            compensations.push(() -> executeUpdateWithNewConn(postgresProvider,
                    "UPDATE tickets SET status = 'active' WHERE ticket_id = ?", req.ticketId()));

            transactionManager.commitTransaction(tx.getId());
            return "Ticket " + req.ticketId() + " transferred to customer " + req.newCustomerId();
        } catch (Exception e) {
            runCompensations(tx.getId(), compensations, e);
            if (tx.isActive()) transactionManager.abortTransaction(tx.getId());
            throw new IllegalStateException("Transfer ticket failed: " + e.getMessage(), e);
        } finally {
            lockManager.releaseAllLocks(tx);
        }
    }

    /**
     * Caz de utilizare 5: Rambursare plată (Refund)
     */
    public String refundPayment(RefundPaymentRequest req) {
        Transaction tx = transactionManager.beginTransaction();
        Deque<CompensationAction> compensations = new ArrayDeque<>();

        try (Connection pg = postgresProvider.getConnection();
             Connection my = mysqlProvider.getConnection()) {
            pg.setAutoCommit(true);
            my.setAutoCommit(true);

            lockManager.acquireLock(tx, new LockResource("payments", String.valueOf(req.paymentId())), LockType.WRITE);
            lockManager.acquireLock(tx, new LockResource("ticket_orders", String.valueOf(req.orderId())), LockType.WRITE);
            lockManager.acquireLock(tx, new LockResource("tickets", String.valueOf(req.ticketId())), LockType.WRITE);
            lockManager.acquireLock(tx, new LockResource("seats", String.valueOf(req.seatId())), LockType.WRITE);

            executeUpdate(my, "UPDATE payments SET status = 'cancelled' WHERE payment_id = ?", req.paymentId());
            compensations.push(() -> executeUpdateWithNewConn(mysqlProvider,
                    "UPDATE payments SET status = 'completed' WHERE payment_id = ?", req.paymentId()));

            executeUpdate(my, "UPDATE ticket_orders SET status = 'cancelled' WHERE order_id = ?", req.orderId());
            compensations.push(() -> executeUpdateWithNewConn(mysqlProvider,
                    "UPDATE ticket_orders SET status = 'confirmed' WHERE order_id = ?", req.orderId()));

            executeUpdate(pg, "UPDATE tickets SET status = 'cancelled' WHERE ticket_id = ?", req.ticketId());
            compensations.push(() -> executeUpdateWithNewConn(postgresProvider,
                    "UPDATE tickets SET status = 'active' WHERE ticket_id = ?", req.ticketId()));

            executeUpdate(pg, "UPDATE seats SET status = 'available' WHERE seat_id = ?", req.seatId());
            compensations.push(() -> executeUpdateWithNewConn(postgresProvider,
                    "UPDATE seats SET status = 'sold' WHERE seat_id = ?", req.seatId()));

            transactionManager.commitTransaction(tx.getId());
            return "Payment " + req.paymentId() + " refunded successfully.";
        } catch (Exception e) {
            runCompensations(tx.getId(), compensations, e);
            if (tx.isActive()) transactionManager.abortTransaction(tx.getId());
            throw new IllegalStateException("Refund failed: " + e.getMessage(), e);
        } finally {
            lockManager.releaseAllLocks(tx);
        }
    }

    /**
     * Caz de utilizare 6: Actualizare preț locuri disponibile pentru un eveniment
     */
    public String updateEventSeatPrice(UpdateEventPriceRequest req) {
        Transaction tx = transactionManager.beginTransaction();
        Deque<CompensationAction> compensations = new ArrayDeque<>();

        try (Connection pg = postgresProvider.getConnection()) {
            pg.setAutoCommit(true);
            lockManager.acquireLock(tx, new LockResource("events", String.valueOf(req.eventId())), LockType.WRITE);

            // Salvează prețurile vechi pentru compensare
            Map<Long, BigDecimal> oldPrices = new HashMap<>();
            try (PreparedStatement ps = pg.prepareStatement(
                    "SELECT seat_id, price FROM seats WHERE event_id = ? AND status = 'available'")) {
                ps.setLong(1, req.eventId());
                try (ResultSet rs = ps.executeQuery()) {
                    while (rs.next()) {
                        oldPrices.put(rs.getLong("seat_id"), rs.getBigDecimal("price"));
                    }
                }
            }

            executeUpdate(pg, "UPDATE seats SET price = ? WHERE event_id = ? AND status = 'available'",
                    req.newPrice(), req.eventId());
            compensations.push(() -> {
                try (Connection c = postgresProvider.getConnection()) {
                    c.setAutoCommit(true);
                    for (Map.Entry<Long, BigDecimal> entry : oldPrices.entrySet()) {
                        executeUpdate(c, "UPDATE seats SET price = ? WHERE seat_id = ?", entry.getValue(), entry.getKey());
                    }
                }
            });

            transactionManager.commitTransaction(tx.getId());
            return "Updated price for " + oldPrices.size() + " available seats.";
        } catch (Exception e) {
            runCompensations(tx.getId(), compensations, e);
            if (tx.isActive()) transactionManager.abortTransaction(tx.getId());
            throw new IllegalStateException("Price update failed: " + e.getMessage(), e);
        } finally {
            lockManager.releaseAllLocks(tx);
        }
    }

    /**
     * Caz de utilizare 7: Interogare disponibilitate eveniment + detalii comandă (doar READ locks, fără compensări)
     */
    public Map<String, Object> getEventAvailability(long eventId, long customerId) {
        Transaction tx = transactionManager.beginTransaction();
        try (Connection pg = postgresProvider.getConnection();
             Connection my = mysqlProvider.getConnection()) {
            pg.setAutoCommit(true);
            my.setAutoCommit(true);

            lockManager.acquireLock(tx, new LockResource("events", String.valueOf(eventId)), LockType.READ);
            lockManager.acquireLock(tx, new LockResource("customers", String.valueOf(customerId)), LockType.READ);

            int availableSeats = Integer.parseInt(getString(pg,
                    "SELECT COUNT(*) FROM seats WHERE event_id = ? AND status = 'available'", eventId));
            int customerOrders = Integer.parseInt(getString(my,
                    "SELECT COUNT(*) FROM ticket_orders WHERE customer_id = ?", customerId));

            transactionManager.commitTransaction(tx.getId());
            return Map.of(
                    "eventId", eventId,
                    "availableSeats", availableSeats,
                    "customerOrders", customerOrders
            );
        } catch (Exception e) {
            if (tx.isActive()) transactionManager.abortTransaction(tx.getId());
            throw new IllegalStateException("Availability check failed: " + e.getMessage(), e);
        } finally {
            lockManager.releaseAllLocks(tx);
        }
    }

    // ==================== HELPERS ====================

    private void runCompensations(long txId, Deque<CompensationAction> stack, Exception original) {
        while (!stack.isEmpty()) {
            try {
                stack.pop().compensate();
            } catch (Exception ex) {
                original.addSuppressed(ex);
                System.err.println("[COMPENSATE] Failed for tx " + txId + ": " + ex.getMessage());
            }
        }
    }

    private String getString(Connection conn, String sql, Object... params) throws SQLException {
        try (PreparedStatement ps = conn.prepareStatement(sql)) {
            for (int i = 0; i < params.length; i++) ps.setObject(i + 1, params[i]);
            try (ResultSet rs = ps.executeQuery()) {
                if (!rs.next()) throw new IllegalArgumentException("Record not found for query: " + sql);
                return String.valueOf(rs.getObject(1));
            }
        }
    }

    private void executeUpdate(Connection conn, String sql, Object... params) throws SQLException {
        try (PreparedStatement ps = conn.prepareStatement(sql)) {
            for (int i = 0; i < params.length; i++) ps.setObject(i + 1, params[i]);
            ps.executeUpdate();
        }
    }

    private void executeUpdateWithNewConn(Object provider, String sql, Object... params) throws Exception {
        Connection conn = (provider instanceof PostgresConnection p)
                ? p.getConnection()
                : ((MySqlConnection) provider).getConnection();
        try (conn) {
            conn.setAutoCommit(true);
            executeUpdate(conn, sql, params);
        }
    }
}