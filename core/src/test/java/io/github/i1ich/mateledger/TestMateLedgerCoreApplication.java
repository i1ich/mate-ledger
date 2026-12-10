package io.github.i1ich.mateledger;

import org.springframework.boot.SpringApplication;

/** Runs the application locally against a throwaway Testcontainers PostgreSQL. */
public class TestMateLedgerCoreApplication {

    public static void main(String[] args) {
        SpringApplication.from(MateLedgerCoreApplication::main).with(PostgresTestcontainer.class).run(args);
    }
}
