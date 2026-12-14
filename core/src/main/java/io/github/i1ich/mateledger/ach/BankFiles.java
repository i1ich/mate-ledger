package io.github.i1ich.mateledger.ach;

import java.util.List;
import java.util.UUID;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/**
 * Loads what the bank sends. One file is one transaction: a line that cannot be applied refuses the
 * whole file and leaves no trace, so the corrected file can be loaded.
 */
@Service
class BankFiles {

    /** {@code applied}: lines that took effect; {@code ignored}: lines seen in an earlier file. */
    record Loaded(boolean duplicateFile, int applied, int ignored) {
        static final Loaded DUPLICATE = new Loaded(true, 0, 0);
    }

    private final BankFileRepository files;
    private final BankResults results;

    BankFiles(BankFileRepository files, BankResults results) {
        this.files = files;
        this.results = results;
    }

    @Transactional
    public Loaded loadResults(byte[] content) {
        List<BankCsv.ResultLine> lines = BankCsv.results(content);
        files.lockLoading();
        UUID fileId = files.register(BankFileRepository.Kind.RESULTS, content).orElse(null);
        if (fileId == null) {
            return Loaded.DUPLICATE;
        }
        int applied = 0;
        // In file order: a late return comes after the settlement it undoes.
        for (BankCsv.ResultLine line : lines) {
            if (files.add(fileId, line)) {
                results.apply(line);
                applied++;
            }
        }
        return new Loaded(false, applied, lines.size() - applied);
    }

    /** Statement lines move no money; reconciliation compares them with the ledger. */
    @Transactional
    public Loaded loadStatement(byte[] content) {
        List<BankCsv.StatementLine> lines = BankCsv.statement(content);
        files.lockLoading();
        UUID fileId = files.register(BankFileRepository.Kind.STATEMENT, content).orElse(null);
        if (fileId == null) {
            return Loaded.DUPLICATE;
        }
        int applied = 0;
        for (BankCsv.StatementLine line : lines) {
            if (files.add(fileId, line)) {
                applied++;
            }
        }
        return new Loaded(false, applied, lines.size() - applied);
    }
}
