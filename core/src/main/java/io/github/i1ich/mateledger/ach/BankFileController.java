package io.github.i1ich.mateledger.ach;

import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RestController;

@RestController
class BankFileController {

    private final BankFiles files;

    BankFileController(BankFiles files) {
        this.files = files;
    }

    @PostMapping(path = "/internal/ach/results", consumes = "text/csv")
    BankFiles.Loaded results(@RequestBody byte[] file) {
        return files.loadResults(file);
    }

    @PostMapping(path = "/internal/statements", consumes = "text/csv")
    BankFiles.Loaded statement(@RequestBody byte[] file) {
        return files.loadStatement(file);
    }
}
