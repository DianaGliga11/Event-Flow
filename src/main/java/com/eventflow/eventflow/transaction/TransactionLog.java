
package com.eventflow.eventflow.transaction;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

import javax.transaction.xa.Xid;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Base64;
import java.util.List;

@Component
public class TransactionLog {

    private final Path logFile;

    public TransactionLog(
            @Value("${eventflow.transaction.log-path:./data/eventflow-transaction.log}")
            String logPath
    ) {
        this.logFile = Path.of(logPath);
    }

    public synchronized void append(
            long transactionId,
            TransactionLogStatus status,
            Xid postgresXid,
            Xid mysqlXid
    ) throws IOException {

        if (postgresXid == null || mysqlXid == null) {
            throw new IllegalArgumentException("Both Xids are required.");
        }

        String record = String.join("|",
                String.valueOf(Instant.now().toEpochMilli()),
                String.valueOf(transactionId),
                status.name(),
                encodeXid(postgresXid),
                encodeXid(mysqlXid)
        ) + System.lineSeparator();

        Path parent = logFile.toAbsolutePath().getParent();

        if (parent != null) {
            Files.createDirectories(parent);
        }

        try (FileChannel channel = FileChannel.open(
                logFile,
                StandardOpenOption.CREATE,
                StandardOpenOption.WRITE,
                StandardOpenOption.APPEND
        )) {
            ByteBuffer buffer = StandardCharsets.UTF_8.encode(record);

            while (buffer.hasRemaining()) {
                channel.write(buffer);
            }

            // Forcează scrierea pe disc.
            channel.force(true);
        }

        System.out.println(
                "[TRANSACTION LOG] Transaction " + transactionId
                + " -> " + status
        );
    }

    public synchronized List<Entry> readAll() throws IOException {

        List<Entry> entries = new ArrayList<>();

        if (!Files.exists(logFile)) {
            return entries;
        }

        List<String> lines = Files.readAllLines(
                logFile,
                StandardCharsets.UTF_8
        );

        for (String line : lines) {

            if (line.isBlank()) {
                continue;
            }

            String[] fields = line.split("\\|", -1);

            if (fields.length != 5) {
                throw new IOException("Invalid transaction log record: " + line);
            }

            try {
                long timestamp = Long.parseLong(fields[0]);
                long transactionId = Long.parseLong(fields[1]);
                TransactionLogStatus status =
                        TransactionLogStatus.valueOf(fields[2]);

                Xid postgresXid = decodeXid(fields[3]);
                Xid mysqlXid = decodeXid(fields[4]);

                entries.add(new Entry(
                        transactionId,
                        status,
                        postgresXid,
                        mysqlXid,
                        Instant.ofEpochMilli(timestamp)
                ));

            } catch (RuntimeException exception) {
                throw new IOException(
                        "Could not read transaction log record: " + line,
                        exception
                );
            }
        }

        return entries;
    }

    private String encodeXid(Xid xid) {

        Base64.Encoder encoder = Base64.getEncoder();

        return xid.getFormatId() + ","
               + encoder.encodeToString(xid.getGlobalTransactionId()) + ","
               + encoder.encodeToString(xid.getBranchQualifier());
    }

    private Xid decodeXid(String value) {

        String[] parts = value.split(",", -1);

        if (parts.length != 3) {
            throw new IllegalArgumentException("Invalid Xid format.");
        }

        Base64.Decoder decoder = Base64.getDecoder();

        return new SimpleXid(
                Integer.parseInt(parts[0]),
                decoder.decode(parts[1]),
                decoder.decode(parts[2])
        );
    }


    public synchronized long getMaxTransactionId() {

        try {
            return readAll()
                    .stream()
                    .mapToLong(Entry::transactionId)
                    .max()
                    .orElse(0L);

        } catch (IOException exception) {
            throw new IllegalStateException(
                    "Could not read the transaction log to initialize transaction IDs.",
                    exception
            );
        }
    }


    public record Entry(
            long transactionId,
            TransactionLogStatus status,
            Xid postgresXid,
            Xid mysqlXid,
            Instant timestamp
    ) {
    }
}