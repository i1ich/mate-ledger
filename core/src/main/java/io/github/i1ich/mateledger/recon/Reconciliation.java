package io.github.i1ich.mateledger.recon;

import io.github.i1ich.mateledger.ach.BankFileRepository;
import io.github.i1ich.mateledger.web.ApiException;
import java.time.LocalDate;
import java.util.List;
import java.util.UUID;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/** Compares what the bank says with what the ledger says for one business date. */
@Service
class Reconciliation {

    record Run(LocalDate businessDate, int matched, int openBreaks) {
    }

    private final BreakRepository breaks;
    private final BankFileRepository bankFiles;

    Reconciliation(BreakRepository breaks, BankFileRepository bankFiles) {
        this.breaks = breaks;
        this.bankFiles = bankFiles;
    }

    /**
     * Holds the file loading lock, so no file is applied between reading the two sides and no two
     * runs interleave. May be run again at any time: it adds nothing twice and closes what is no
     * longer true.
     */
    @Transactional
    public Run run(LocalDate date) {
        bankFiles.lockLoading();
        Matcher.Result result = Matcher.match(breaks.statementLines(date), breaks.cashPostings(date));
        List<UUID> found = result.differences().stream().map(d -> breaks.save(date, d)).toList();
        breaks.clearAllBut(date, found);
        return new Run(date, result.matched(), breaks.countOpen(date));
    }

    @Transactional(readOnly = true)
    public List<Break> list(LocalDate date, String status) {
        return breaks.list(date, status);
    }

    @Transactional
    public Break resolve(UUID id, String reason) {
        return breaks.resolve(id, reason).orElseThrow(() -> breaks.exists(id)
                ? ApiException.conflict("invalid_state_transition", "only an open break can be resolved")
                : ApiException.notFound("break"));
    }
}
