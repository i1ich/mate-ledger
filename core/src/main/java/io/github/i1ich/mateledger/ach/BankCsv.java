package io.github.i1ich.mateledger.ach;

import io.github.i1ich.mateledger.web.ApiException;
import java.nio.charset.StandardCharsets;
import java.time.LocalDate;
import java.time.format.DateTimeParseException;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.function.Function;

/**
 * Parses the two files a bank sends, in the format {@code bank-sim} writes. Deliberately strict:
 * no field of these files contains a comma or a quote, so anything that does is refused.
 */
final class BankCsv {

    static final String RESULTS_HEADER = "line_id,reference,type,outcome,return_code,date,amount,currency";
    static final String STATEMENT_HEADER = "line_id,date,reference,amount,description";

    enum Type { DEBIT, CREDIT }

    enum Outcome { SETTLED, RETURNED }

    record ResultLine(String lineId, UUID reference, Type type, Outcome outcome, String returnCode, LocalDate date,
                      long amount, String currency) {
    }

    record StatementLine(String lineId, LocalDate date, String reference, long amount, String description) {
    }

    private BankCsv() {
    }

    static List<ResultLine> results(byte[] file) {
        return parse(file, RESULTS_HEADER, f -> {
            Outcome outcome = Outcome.valueOf(f[3]);
            if ((outcome == Outcome.RETURNED) == f[4].isEmpty()) {
                throw new IllegalArgumentException("a return code goes with RETURNED and only with it");
            }
            long amount = Long.parseLong(f[6]);
            if (amount <= 0) {
                throw new IllegalArgumentException("amount must be positive");
            }
            return new ResultLine(required(f[0]), UUID.fromString(f[1]), Type.valueOf(f[2]), outcome,
                    f[4].isEmpty() ? null : f[4], LocalDate.parse(f[5]), amount, required(f[7]));
        });
    }

    static List<StatementLine> statement(byte[] file) {
        return parse(file, STATEMENT_HEADER, f -> new StatementLine(
                required(f[0]), LocalDate.parse(f[1]), required(f[2]), Long.parseLong(f[3]), f[4]));
    }

    private static <T> List<T> parse(byte[] file, String header, Function<String[], T> toLine) {
        List<String> lines = new String(file, StandardCharsets.UTF_8).lines().toList();
        if (lines.isEmpty() || !lines.getFirst().equals(header)) {
            throw invalid("the first line must be " + header);
        }
        int columns = header.split(",").length;
        List<T> parsed = new ArrayList<>();
        for (int i = 1; i < lines.size(); i++) {
            String line = lines.get(i);
            if (line.isBlank()) {
                continue;
            }
            String[] fields = line.split(",", -1);
            if (fields.length != columns || line.indexOf('"') >= 0) {
                throw invalid("line " + (i + 1) + ": expected " + columns + " unquoted fields");
            }
            try {
                parsed.add(toLine.apply(fields));
            } catch (IllegalArgumentException | DateTimeParseException e) {
                throw invalid("line " + (i + 1) + ": " + e.getMessage());
            }
        }
        return parsed;
    }

    private static String required(String field) {
        if (field.isEmpty()) {
            throw new IllegalArgumentException("a required field is empty");
        }
        return field;
    }

    private static ApiException invalid(String detail) {
        return ApiException.badRequest("validation_error", detail);
    }
}
