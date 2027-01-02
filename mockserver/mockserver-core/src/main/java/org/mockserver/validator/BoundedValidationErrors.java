package org.mockserver.validator;

import org.mockserver.configuration.ConfigurationProperties;

import java.io.Serializable;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.function.Predicate;
import java.util.function.UnaryOperator;

import static org.mockserver.validator.jsonschema.JsonSchemaValidator.raiseLimitToShowMore;

/**
 * A list of validation error texts that keeps errors until their characters reach {@code maxJsonSchemaErrorCharacters}.
 * Each later error, or each entry the caller {@linkplain #notChecked(int) did not check}, is only counted (an entry
 * that is itself a report beginning "N errors:" counts as N errors), and the last element then says how many were left out, so the last element may be that summary line rather than an error.
 * Lists that share a {@link Budget} keep at most that many characters between them. The limit is read when the first
 * error is added. Errors can only be appended: every other change throws {@link UnsupportedOperationException}.
 */
public class BoundedValidationErrors extends ArrayList<String> {

    private static final long serialVersionUID = 1L;

    private final Budget budget;
    private long notShown;
    private int notChecked;
    private boolean omissionAdded;
    // the weight of each kept line added with add(String, long), by index, so a list that copies this one counts it alike
    private Map<Integer, Long> weights;

    public BoundedValidationErrors() {
        this(new Budget());
    }

    /**
     * A list that keeps errors only while {@code budget}, which other lists may share, has characters left.
     */
    public BoundedValidationErrors(Budget budget) {
        this.budget = budget;
    }

    /**
     * {@code errors} as kept within {@code budget}: unchanged when empty, otherwise a list whose errors past the
     * budget are only counted, so it is empty exactly when {@code errors} is.
     */
    public static List<String> within(Budget budget, List<String> errors) {
        if (errors == null || errors.isEmpty()) {
            return errors;
        }
        BoundedValidationErrors bounded = new BoundedValidationErrors(budget);
        bounded.addAll(errors);
        return bounded;
    }

    @Override
    public boolean add(String error) {
        if (keepsAnother()) {
            return keep(error);
        }
        notShown += Budget.errorCount(error);
        updateOmission();
        return false;
    }

    /**
     * As {@link #add(String)}, for an {@code error} that stands for {@code errors} errors, such as a line counting the
     * errors a report left out: once this list, or a list that later copies it, is full it counts as that many. A line
     * that stands for no errors is not counted.
     */
    public boolean add(String error, long errors) {
        if (keepsAnother()) {
            if (weights == null) {
                weights = new HashMap<>();
            }
            weights.put(super.size(), errors);
            return keep(error);
        }
        if (errors > 0) {
            notShown += errors;
            updateOmission();
        }
        return false;
    }

    private boolean keepsAnother() {
        return notShown == 0 && notChecked == 0 && budget.hasCharactersLeft();
    }

    private boolean keep(String error) {
        budget.characters += error == null ? 0 : error.length();
        return super.add(error);
    }

    @Override
    public boolean addAll(Collection<? extends String> errors) {
        if (errors instanceof BoundedValidationErrors) {
            return addKeptAndCounts((BoundedValidationErrors) errors);
        }
        boolean added = false;
        for (String error : errors) {
            added |= add(error);
        }
        return added;
    }

    private boolean addKeptAndCounts(BoundedValidationErrors errors) {
        boolean added = false;
        int kept = errors.size() - (errors.omissionAdded ? 1 : 0);
        for (int i = 0; i < kept; i++) {
            Long weight = errors.weights == null ? null : errors.weights.get(i);
            added |= weight == null ? add(errors.get(i)) : add(errors.get(i), weight);
        }
        if (errors.notShown > 0 || errors.notChecked > 0) {
            notShown += errors.notShown;
            notChecked += errors.notChecked;
            updateOmission();
        }
        return added;
    }

    /**
     * @return true once the errors kept have reached the limit, so the caller can stop checking further entries
     */
    public boolean isFull() {
        return !isEmpty() && (notShown > 0 || notChecked > 0 || !budget.hasCharactersLeft());
    }

    /**
     * Records that {@code entries} more entries were not checked because the list {@linkplain #isFull() is full}.
     */
    public void notChecked(int entries) {
        if (entries > 0) {
            notChecked += entries;
            updateOmission();
        }
    }

    /**
     * How many entries were {@linkplain #notChecked(int) not checked} and how to check more, or {@code null} when none were left.
     */
    public String notCheckedText() {
        return notChecked == 0 ? null : notChecked + (notChecked > 1 ? " more entries not checked" : " more entry not checked") + ", " + raiseLimitToShowMore(budget.maxCharacters());
    }

    private void updateOmission() {
        StringBuilder omission = new StringBuilder();
        if (notShown > 0) {
            boolean anyShown = super.size() > (omissionAdded ? 1 : 0);
            omission.append(notShown).append(anyShown ? " more error" : " error").append(notShown > 1 ? "s not shown" : " not shown");
        }
        if (notChecked > 0) {
            omission.append(omission.length() > 0 ? " and " : "").append(notChecked).append(notChecked > 1 ? " more entries not checked" : " more entry not checked");
        }
        omission.append(", ").append(raiseLimitToShowMore(budget.maxCharacters()));
        if (omissionAdded) {
            super.set(super.size() - 1, omission.toString());
        } else {
            omissionAdded = true;
            super.add(omission.toString());
        }
    }

    @Override
    public void add(int index, String error) {
        throw new UnsupportedOperationException();
    }

    @Override
    public boolean addAll(int index, Collection<? extends String> errors) {
        throw new UnsupportedOperationException();
    }

    @Override
    public String set(int index, String error) {
        throw new UnsupportedOperationException();
    }

    @Override
    public String remove(int index) {
        throw new UnsupportedOperationException();
    }

    @Override
    public boolean remove(Object error) {
        throw new UnsupportedOperationException();
    }

    @Override
    public boolean removeAll(Collection<?> errors) {
        throw new UnsupportedOperationException();
    }

    @Override
    public boolean retainAll(Collection<?> errors) {
        throw new UnsupportedOperationException();
    }

    @Override
    public boolean removeIf(Predicate<? super String> filter) {
        throw new UnsupportedOperationException();
    }

    @Override
    protected void removeRange(int fromIndex, int toIndex) {
        throw new UnsupportedOperationException();
    }

    @Override
    public void replaceAll(UnaryOperator<String> operator) {
        throw new UnsupportedOperationException();
    }

    @Override
    public void sort(Comparator<? super String> comparator) {
        throw new UnsupportedOperationException();
    }

    @Override
    public void clear() {
        throw new UnsupportedOperationException();
    }

    @Override
    public List<String> subList(int fromIndex, int toIndex) {
        return Collections.unmodifiableList(super.subList(fromIndex, toIndex));
    }

    /**
     * The characters of error text that one or more {@link BoundedValidationErrors} may keep between them.
     */
    public static final class Budget implements Serializable {

        private static final long serialVersionUID = 1L;

        private long maxCharacters = -1;
        private long characters;

        // the last context and field given a line saying their validation errors were not shown; see firstNotShownIn
        private transient Object notShownContext;
        private transient Object notShownField;

        /**
         * {@code report} while this budget has characters left, otherwise a line saying how many errors it held
         * were not shown; an empty or null report is returned unchanged.
         */
        public String keep(String report) {
            if (report == null || report.isEmpty() || hasCharactersLeft()) {
                characters += report == null ? 0 : report.length();
                return report;
            }
            return notShown(report);
        }

        /**
         * True, charging {@code characters}, while this budget has characters left; false, charging nothing, once
         * it has none.
         */
        public boolean keeps(long characters) {
            if (!hasCharactersLeft()) {
                return false;
            }
            this.characters += characters;
            return true;
        }

        /**
         * A line saying the errors of {@code report} were not shown and how to show more.
         */
        public String notShown(String report) {
            int length = errorCountLength(report);
            return (length > 0 ? report.substring(0, length) : "validation errors") + " not shown, " + raiseLimitToShowMore(maxCharacters());
        }

        /**
         * True unless the last call was for the same {@code context} and {@code field}, so a context records one
         * not-shown line per field however many values fail after the budget is used up.
         */
        public boolean firstNotShownIn(Object context, Object field) {
            if (isNotShownIn(context, field)) {
                return false;
            }
            notShownContext = context;
            notShownField = field;
            return true;
        }

        /**
         * True once this budget has no characters left and {@link #firstNotShownIn} was last called for
         * {@code context} and {@code field}, so a failure there would record nothing.
         */
        public boolean isNotShownIn(Object context, Object field) {
            return context == notShownContext && field == notShownField && !hasCharactersLeft();
        }

        static long errorCount(String error) {
            if (errorCountLength(error) > 0) {
                try {
                    return Long.parseLong(error.substring(0, error.indexOf(' ')));
                } catch (NumberFormatException e) {
                    return 1;
                }
            }
            return 1;
        }

        /**
         * The length of a leading "N error" or "N errors" (N being ASCII digits) when a colon follows it, otherwise
         * -1; parsed by hand rather than by regex, as reports can hold user data.
         */
        private static int errorCountLength(String text) {
            if (text == null) {
                return -1;
            }
            int digits = 0;
            while (digits < text.length() && text.charAt(digits) >= '0' && text.charAt(digits) <= '9') {
                digits++;
            }
            if (digits == 0 || !text.startsWith(" error", digits)) {
                return -1;
            }
            int end = digits + " error".length();
            if (end < text.length() && text.charAt(end) == 's') {
                end++;
            }
            return end < text.length() && text.charAt(end) == ':' ? end : -1;
        }

        private boolean hasCharactersLeft() {
            return characters < maxCharacters();
        }

        private long maxCharacters() {
            if (maxCharacters < 0) {
                maxCharacters = ConfigurationProperties.maxJsonSchemaErrorCharacters();
            }
            return maxCharacters;
        }
    }
}
