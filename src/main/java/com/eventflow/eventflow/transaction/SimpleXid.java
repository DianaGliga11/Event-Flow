package com.eventflow.eventflow.transaction;

import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;

import javax.transaction.xa.Xid;

public class SimpleXid implements Xid {

    private final int formatId;

    private final byte[] globalTransactionId;
    private final byte[] branchQualifier;

    public SimpleXid(long transactionId, String database) {

        this.globalTransactionId = ByteBuffer.allocate(Long.BYTES)
                .putLong(transactionId)
                .array();

        this.branchQualifier = database.getBytes(StandardCharsets.UTF_8);

        if (branchQualifier.length > Xid.MAXBQUALSIZE) {
            throw new IllegalArgumentException("Branch qualifier is too long.");
        }
        this.formatId = 1001;
    }


    public SimpleXid(int formatId, byte[] globalTransactionId, byte[] branchQualifier) {
        if (globalTransactionId == null || globalTransactionId.length > Xid.MAXGTRIDSIZE) {
            throw new IllegalArgumentException("Invalid global transaction ID.");
        }

        if (branchQualifier == null || branchQualifier.length > Xid.MAXBQUALSIZE) {
            throw new IllegalArgumentException("Invalid branch qualifier.");
        }

        this.globalTransactionId = globalTransactionId.clone();
        this.branchQualifier = branchQualifier.clone();

        this.formatId = formatId;
    }

    @Override
    public int getFormatId() {
        return formatId;
    }

    @Override
    public byte[] getGlobalTransactionId() {
        return globalTransactionId.clone();
    }

    @Override
    public byte[] getBranchQualifier() {
        return branchQualifier.clone();
    }
    @Override
    public boolean equals(Object object) {
        if (this == object) return true;
        if (!(object instanceof Xid other)) return false;

        return getFormatId() == other.getFormatId()
               && Arrays.equals(globalTransactionId, other.getGlobalTransactionId())
               && Arrays.equals(branchQualifier, other.getBranchQualifier());
    }

    @Override
    public int hashCode() {
        int result = Integer.hashCode(formatId);
        result = 31 * result + Arrays.hashCode(globalTransactionId);
        result = 31 * result + Arrays.hashCode(branchQualifier);
        return result;
    }
}
