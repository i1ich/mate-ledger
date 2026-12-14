package io.github.i1ich.mateledger.ach;

import java.time.LocalDate;
import java.util.UUID;
import org.springframework.format.annotation.DateTimeFormat;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

@RestController
@RequestMapping("/internal/ach/batches")
class BatchController {

    private final Batches batches;

    BatchController(Batches batches) {
        this.batches = batches;
    }

    @PostMapping
    ResponseEntity<String> build(@RequestParam @DateTimeFormat(iso = DateTimeFormat.ISO.DATE) LocalDate date) {
        return csv(batches.build(date));
    }

    @GetMapping("/{batchId}")
    ResponseEntity<String> get(@PathVariable UUID batchId) {
        return csv(batches.get(batchId));
    }

    private static ResponseEntity<String> csv(Batches.Batch batch) {
        return ResponseEntity.ok()
                .header("Content-Type", "text/csv;charset=UTF-8")
                .header("Mate-Batch-Id", batch.id().toString())
                .body(batch.csv());
    }
}
