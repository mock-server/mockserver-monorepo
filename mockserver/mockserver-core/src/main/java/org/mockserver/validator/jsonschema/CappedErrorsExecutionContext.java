package org.mockserver.validator.jsonschema;

import com.networknt.schema.Error;
import com.networknt.schema.ExecutionConfig;
import com.networknt.schema.ExecutionContext;
import org.mockserver.configuration.ConfigurationProperties;

import java.util.AbstractList;
import java.util.Collection;
import java.util.List;
import java.util.RandomAccess;

/**
 * An {@link ExecutionContext} that keeps at most a fixed number of errors in total across all of its error lists;
 * every further one is stored as the shared {@link #NOT_KEPT} placeholder. Each list still grows by exactly one
 * element per error, so every size and emptiness check networknt makes, and therefore every pass or fail and every
 * dropped annotation, is the same as with plain lists. Only the content of the errors past the limit is lost.
 * <p>
 * networknt creates each error with {@code add} and copies errors from one list to another with {@code addAll}, so
 * only {@code add} counts towards the limit and {@code addAll} copies its errors unchanged.
 */
final class CappedErrorsExecutionContext extends ExecutionContext {

    /**
     * Stands for an error that was not kept; the report counts it as not shown.
     */
    static final Error NOT_KEPT = Error.builder().keyword("maxJsonSchemaErrorCharacters").message("error not kept").build();

    // this many errors are kept before the limit is read, so a validation with fewer errors never reads it
    static final int ALWAYS_KEPT = 1_000;
    // a kept error is formatted as at least this many characters, so more than limit / this cannot all be shown
    static final int MIN_CHARACTERS_PER_ERROR = 32;

    private final int alwaysKept;
    private int kept;
    private int admitted;

    CappedErrorsExecutionContext(ExecutionConfig executionConfig) {
        this(executionConfig, ALWAYS_KEPT, -1);
    }

    /**
     * A context that keeps exactly {@code kept} errors, without reading the configured limit.
     */
    CappedErrorsExecutionContext(ExecutionConfig executionConfig, int kept) {
        this(executionConfig, kept, kept);
    }

    private CappedErrorsExecutionContext(ExecutionConfig executionConfig, int alwaysKept, int kept) {
        super(executionConfig);
        this.alwaysKept = alwaysKept;
        this.kept = kept;
        super.setErrors(new CappedList(super.getErrors()));
    }

    @Override
    public void setErrors(List<Error> errors) {
        super.setErrors(errors == null || errors instanceof CappedList ? errors : new CappedList(errors));
    }

    static int keptErrors(long maxCharacters) {
        return (int) Math.max(ALWAYS_KEPT, Math.min(Integer.MAX_VALUE, maxCharacters / MIN_CHARACTERS_PER_ERROR));
    }

    private Error admit(Error error) {
        if (error == NOT_KEPT) {
            return error;
        }
        if (admitted >= alwaysKept) {
            if (kept < 0) {
                kept = keptErrors(ConfigurationProperties.maxJsonSchemaErrorCharacters());
            }
            if (admitted >= kept) {
                return NOT_KEPT;
            }
        }
        admitted++;
        return error;
    }

    private final class CappedList extends AbstractList<Error> implements RandomAccess {

        private final List<Error> errors;

        private CappedList(List<Error> errors) {
            this.errors = errors;
        }

        @Override
        public Error get(int index) {
            return errors.get(index);
        }

        @Override
        public int size() {
            return errors.size();
        }

        @Override
        public Error set(int index, Error error) {
            return errors.set(index, error);
        }

        @Override
        public void add(int index, Error error) {
            errors.add(index, admit(error));
            modCount++;
        }

        @Override
        public boolean addAll(Collection<? extends Error> copied) {
            modCount++;
            return errors.addAll(copied);
        }

        @Override
        public boolean addAll(int index, Collection<? extends Error> copied) {
            modCount++;
            return errors.addAll(index, copied);
        }

        @Override
        public Error remove(int index) {
            modCount++;
            return errors.remove(index);
        }

        @Override
        public void clear() {
            modCount++;
            errors.clear();
        }
    }
}
