package com.lingcanvas.ai.campaign;

import com.lingcanvas.ai.outbox.LocalEvents;
import java.sql.SQLException;
import java.sql.SQLNonTransientConnectionException;
import java.sql.SQLRecoverableException;
import java.sql.SQLSyntaxErrorException;
import java.sql.SQLTimeoutException;
import java.sql.SQLTransientConnectionException;
import java.util.Set;
import java.util.concurrent.RejectedExecutionException;
import org.springframework.dao.CannotAcquireLockException;
import org.springframework.dao.DataAccessResourceFailureException;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.dao.DeadlockLoserDataAccessException;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.dao.InvalidDataAccessResourceUsageException;
import org.springframework.dao.PessimisticLockingFailureException;
import org.springframework.dao.QueryTimeoutException;
import org.springframework.jdbc.BadSqlGrammarException;
import org.springframework.jdbc.CannotGetJdbcConnectionException;
import org.springframework.transaction.TransactionSystemException;

/**
 * Stage B03 deterministic exception classifier following Section 4.2 priority order:
 * 1. Commit/rollback outcome unknown (TransactionSystemException / commit-stage I/O failure) -> never blind-split.
 * 2. Dependency outage / connection loss / full DB timeout -> stop splitting immediately.
 * 3. Lock conflict / deadlock (confirmed rollback) -> bounded retry after releasing permits, never split.
 * 4. Runtime fence / budget busy -> defer without splitting.
 * 5. Mixed fence (terminal + fenced QUEUED in same chunk) -> separate terminal items cleanly.
 * 6. Unknown JDBC update count (-2 / wrong length / unproven 0) -> single-item verification, not poison.
 * 7. Batch stock / duplicate-user conflict -> split to evaluate exact single-item business refusals.
 * 8. Isolatable single-item data/constraint anomaly (when DB is healthy) -> controlled binary split.
 * 9. Shared schema/code/unknown error -> stop splitting and alert.
 */
final class ConfirmationFailureClassifier {
    private static final Set<Integer> LOCK_CONFLICT_CODES = Set.of(1205, 1213);
    private static final Set<Integer> CONNECTION_OR_TIMEOUT_CODES = Set.of(1040, 1152, 1153, 1158, 1159, 1160, 1161, 1317, 1927, 2002, 2003, 2006, 2013, 3024);
    private static final Set<Integer> SCHEMA_OR_SYNTAX_CODES = Set.of(1054, 1064, 1146, 1136, 1305);
    private static final Set<Integer> ISOLATABLE_ROW_CODES = Set.of(1048, 1062, 1264, 1265, 1366, 1406, 1451, 1452, 3819);

    enum Kind {
        OUTCOME_UNKNOWN,
        DEPENDENCY_OUTAGE,
        LOCK_CONFLICT,
        FENCED_OR_BUSY,
        MIXED_FENCE,
        UNKNOWN_BATCH_COUNT,
        BATCH_STOCK_OR_BUSINESS_CONFLICT,
        ISOLATABLE_DATA_ERROR,
        SHARED_OR_UNKNOWN_ERROR
    }

    record Classification(Kind kind, String errorCode, String signature) {}

    /** Raised inside confirmBatch for a single-item data/identity/snapshot/consumed-but-queued anomaly. */
    static final class IsolatableDataException extends IllegalStateException {
        private final String errorCode;

        IsolatableDataException(String errorCode, String message) {
            super(message);
            this.errorCode = errorCode;
        }

        String errorCode() { return errorCode; }
    }

    /** Raised when a batch contains both verified terminal items and fenced QUEUED items. */
    static final class MixedFenceSplitException extends RuntimeException {
        MixedFenceSplitException() { super("Mixed verified terminal and fenced queued items", null, false, false); }
    }

    /** Raised when conditional stock update or same-user overlap requires smaller/single business evaluation. */
    static final class BatchBusinessConflictException extends RuntimeException {
        private final String errorCode;

        BatchBusinessConflictException(String errorCode) {
            super(errorCode, null, false, false);
            this.errorCode = errorCode;
        }

        String errorCode() { return errorCode; }
    }

    private ConfirmationFailureClassifier() {}

    static Classification classify(Throwable failure, boolean duringCommitPhase) {
        if (failure == null) {
            return new Classification(Kind.SHARED_OR_UNKNOWN_ERROR, "UNKNOWN", "null");
        }
        // 1. Commit-stage failure or TransactionSystemException -> outcome unknown! Never blind-split.
        if (hasCause(failure, TransactionSystemException.class)) {
            return new Classification(Kind.OUTCOME_UNKNOWN, "COMMIT_OUTCOME_UNKNOWN", "TransactionSystemException");
        }
        if (duringCommitPhase && isConnectionOrTimeout(failure)) {
            return new Classification(Kind.OUTCOME_UNKNOWN, "COMMIT_LINK_LOST", sqlSignature(failure));
        }
        // 2. Runtime fence / concurrency budget / queue-count mismatch -> never split as bad data.
        if (hasCause(failure, RejectedExecutionException.class)
                || hasCause(failure, CampaignPressure.QueueCountMismatch.class)) {
            return new Classification(Kind.FENCED_OR_BUSY, failure.getClass().getSimpleName(), failure.getClass().getSimpleName());
        }
        // 3. Mixed fence (terminal + fenced QUEUED) -> separate verified terminal items cleanly.
        if (hasCause(failure, MixedFenceSplitException.class)) {
            return new Classification(Kind.MIXED_FENCE, "MIXED_FENCE", "MixedFenceSplitException");
        }
        // 4. Unknown JDBC batch update count (-2 / length mismatch / unproven 0) -> single verification, not poison.
        if (hasCause(failure, LocalEvents.BatchUpdateCountException.class)) {
            return new Classification(Kind.UNKNOWN_BATCH_COUNT, "UNKNOWN_BATCH_COUNT", "BatchUpdateCountException");
        }
        // 5. Explicit batch stock / duplicate-user conflict -> split to evaluate exact single-item refusals.
        BatchBusinessConflictException biz = findCause(failure, BatchBusinessConflictException.class);
        if (biz != null) {
            return new Classification(Kind.BATCH_STOCK_OR_BUSINESS_CONFLICT, biz.errorCode(), biz.errorCode());
        }
        // 6. Explicit per-item isolatable data error (identity mismatch, bad snapshot, consumed-but-queued).
        IsolatableDataException iso = findCause(failure, IsolatableDataException.class);
        if (iso != null) {
            return new Classification(Kind.ISOLATABLE_DATA_ERROR, iso.errorCode(), iso.errorCode());
        }
        // 7. Lock conflict / deadlock (confirmed rolled back) -> release permits, random backoff, max 3 attempts.
        if (isLockConflict(failure)) {
            return new Classification(Kind.LOCK_CONFLICT, "LOCK_CONFLICT", sqlSignature(failure));
        }
        // 8. Connection loss / pool exhausted / DB timeout -> global outage, stop splitting.
        if (isConnectionOrTimeout(failure)) {
            return new Classification(Kind.DEPENDENCY_OUTAGE, "DB_UNAVAILABLE", sqlSignature(failure));
        }
        // 9. Shared SQL grammar / schema defects -> stop splitting and alert.
        if (isSchemaOrSyntaxDefect(failure)) {
            return new Classification(Kind.SHARED_OR_UNKNOWN_ERROR, "SCHEMA_OR_SQL_ERROR", sqlSignature(failure));
        }
        // 10. DataIntegrityViolation / DuplicateKey -> only split when attributable to row-level constraint!
        if (hasCause(failure, DuplicateKeyException.class) || hasCause(failure, DataIntegrityViolationException.class)) {
            SQLException sql = findCause(failure, SQLException.class);
            if (sql == null || ISOLATABLE_ROW_CODES.contains(sql.getErrorCode())) {
                String code = sql != null && sql.getErrorCode() > 0
                        ? "SQL_INTEGRITY_" + sql.getErrorCode()
                        : "DATA_INTEGRITY_VIOLATION";
                return new Classification(Kind.ISOLATABLE_DATA_ERROR, code, sqlSignature(failure));
            }
            return new Classification(Kind.SHARED_OR_UNKNOWN_ERROR, "UNKNOWN_INTEGRITY_" + sql.getErrorCode(), sqlSignature(failure));
        }
        // 11. Everything else -> shared or unknown defect, stop splitting and alert.
        return new Classification(Kind.SHARED_OR_UNKNOWN_ERROR, failure.getClass().getSimpleName(), sqlSignature(failure));
    }

    private static boolean isLockConflict(Throwable failure) {
        if (hasCause(failure, PessimisticLockingFailureException.class)
                || hasCause(failure, DeadlockLoserDataAccessException.class)
                || hasCause(failure, CannotAcquireLockException.class)) {
            return true;
        }
        SQLException sql = findCause(failure, SQLException.class);
        if (sql == null) return false;
        return LOCK_CONFLICT_CODES.contains(sql.getErrorCode()) || "40001".equals(sql.getSQLState());
    }

    private static boolean isConnectionOrTimeout(Throwable failure) {
        if (hasCause(failure, CannotGetJdbcConnectionException.class)
                || hasCause(failure, DataAccessResourceFailureException.class)
                || hasCause(failure, QueryTimeoutException.class)
                || hasCause(failure, SQLTransientConnectionException.class)
                || hasCause(failure, SQLNonTransientConnectionException.class)
                || hasCause(failure, SQLRecoverableException.class)
                || hasCause(failure, SQLTimeoutException.class)) {
            return true;
        }
        SQLException sql = findCause(failure, SQLException.class);
        if (sql == null) return false;
        String state = sql.getSQLState();
        return CONNECTION_OR_TIMEOUT_CODES.contains(sql.getErrorCode())
                || (state != null && state.startsWith("08"));
    }

    private static boolean isSchemaOrSyntaxDefect(Throwable failure) {
        if (hasCause(failure, BadSqlGrammarException.class)
                || hasCause(failure, InvalidDataAccessResourceUsageException.class)
                || hasCause(failure, SQLSyntaxErrorException.class)) {
            return true;
        }
        SQLException sql = findCause(failure, SQLException.class);
        return sql != null && SCHEMA_OR_SYNTAX_CODES.contains(sql.getErrorCode());
    }

    private static String sqlSignature(Throwable failure) {
        SQLException sql = findCause(failure, SQLException.class);
        if (sql != null) {
            return "SQL:" + sql.getErrorCode() + ":" + (sql.getSQLState() == null ? "-" : sql.getSQLState());
        }
        return failure.getClass().getSimpleName();
    }

    static <T extends Throwable> boolean hasCause(Throwable failure, Class<T> type) {
        return findCause(failure, type) != null;
    }

    static <T extends Throwable> T findCause(Throwable failure, Class<T> type) {
        Throwable cur = failure;
        int guard = 0;
        while (cur != null && guard++ < 32) {
            if (type.isInstance(cur)) return type.cast(cur);
            cur = cur.getCause();
        }
        return null;
    }
}
