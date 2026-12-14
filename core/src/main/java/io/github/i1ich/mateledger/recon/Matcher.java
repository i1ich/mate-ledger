package io.github.i1ich.mateledger.recon;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

/**
 * Matches the statement lines of one business date to its BANK_CASH postings by reference and
 * signed amount. Pure: it reads nothing and writes nothing.
 */
final class Matcher {

    record Line(String lineId, String reference, long amount) {
    }

    record CashPosting(long postingId, String entryType, String reference, long amount) {
    }

    /** One side is null, except for an amount mismatch. */
    record Difference(BreakType type, Line line, CashPosting posting) {

        String reference() {
            return line != null ? line.reference() : posting.reference();
        }
    }

    record Result(int matched, List<Difference> differences) {
    }

    private record Money(String reference, long amount) {
    }

    private Matcher() {
    }

    static Result match(List<Line> lines, List<CashPosting> postings) {
        List<CashPosting> unmatched = new ArrayList<>(postings);
        List<Line> leftOver = new ArrayList<>();
        Set<Money> seen = new HashSet<>();
        int matched = 0;

        // Exact matches first, so that a line with a wrong amount cannot take another line's posting.
        for (Line line : lines) {
            CashPosting exact = unmatched.stream()
                    .filter(p -> p.reference().equals(line.reference()) && p.amount() == line.amount())
                    .findFirst().orElse(null);
            if (exact == null) {
                leftOver.add(line);
            } else {
                unmatched.remove(exact);
                seen.add(new Money(line.reference(), line.amount()));
                matched++;
            }
        }

        List<Difference> differences = new ArrayList<>();
        for (Line line : leftOver) {
            // The bank reports money it has already reported.
            if (!seen.add(new Money(line.reference(), line.amount()))) {
                differences.add(new Difference(BreakType.DUPLICATE, line, null));
                continue;
            }
            // Same event and same direction, other amount.
            CashPosting other = unmatched.stream()
                    .filter(p -> p.reference().equals(line.reference())
                            && Long.signum(p.amount()) == Long.signum(line.amount()))
                    .findFirst().orElse(null);
            if (other == null) {
                differences.add(new Difference(BreakType.MISSING_IN_LEDGER, line, null));
            } else {
                unmatched.remove(other);
                differences.add(new Difference(BreakType.AMOUNT_MISMATCH, line, other));
            }
        }
        unmatched.forEach(p -> differences.add(new Difference(BreakType.MISSING_IN_BANK, null, p)));
        return new Result(matched, differences);
    }
}
