package io.github.i1ich.mateledger.recon;

import jakarta.validation.Valid;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Size;
import java.time.LocalDate;
import java.util.List;
import java.util.UUID;
import org.springframework.format.annotation.DateTimeFormat;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

@RestController
@RequestMapping("/internal/recon")
class ReconController {

    record ResolveRequest(@NotBlank @Size(max = 1000) String reason) {
    }

    private final Reconciliation reconciliation;

    ReconController(Reconciliation reconciliation) {
        this.reconciliation = reconciliation;
    }

    @PostMapping("/runs")
    Reconciliation.Run run(@RequestParam @DateTimeFormat(iso = DateTimeFormat.ISO.DATE) LocalDate date) {
        return reconciliation.run(date);
    }

    @GetMapping("/breaks")
    List<Break> breaks(@RequestParam(required = false) @DateTimeFormat(iso = DateTimeFormat.ISO.DATE) LocalDate date,
                       @RequestParam(required = false) String status) {
        return reconciliation.list(date, status);
    }

    @PostMapping("/breaks/{breakId}/resolve")
    Break resolve(@PathVariable UUID breakId, @Valid @RequestBody ResolveRequest request) {
        return reconciliation.resolve(breakId, request.reason());
    }
}
