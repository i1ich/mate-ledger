package io.github.i1ich.mateledger;

import static org.assertj.core.api.Assertions.assertThat;

import org.junit.jupiter.api.AfterEach;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.annotation.Import;
import org.springframework.jdbc.core.simple.JdbcClient;

/**
 * Base for every test that needs the database. All subclasses share one Spring context, so one
 * PostgreSQL 17 container serves the whole test run.
 *
 * <p>After every test the whole journal must still sum to zero per currency: proof 1 of PLAN.md,
 * checked continuously rather than in one dedicated test.
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@Import(PostgresTestcontainer.class)
public abstract class IntegrationTest {

    @Autowired
    protected JdbcClient jdbc;

    @AfterEach
    void wholeJournalStillBalances() {
        var unbalanced = jdbc.sql("""
                SELECT currency || ' ' || sum(amount) FROM core.posting
                GROUP BY currency HAVING sum(amount) <> 0
                """).query(String.class).list();
        assertThat(unbalanced).as("currencies whose postings do not sum to zero").isEmpty();
    }
}
