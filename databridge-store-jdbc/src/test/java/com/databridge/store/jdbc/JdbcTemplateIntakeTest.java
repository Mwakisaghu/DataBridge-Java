package com.databridge.store.jdbc;

import com.databridge.core.service.Fixture;
import com.databridge.core.service.TemplateIntakeContract;

import java.nio.file.Path;

/** The intake-by-template contract against the database schema (V8 scope columns). */
class JdbcTemplateIntakeTest extends TemplateIntakeContract {
    @Override
    protected Fixture fixture(Path tmp) {
        javax.sql.DataSource ds = TestDatabase.create();
        JdbcRepositories r = new JdbcRepositories(ds);
        JdbcValidationRepositories v = new JdbcValidationRepositories(ds);
        return new Fixture(tmp, r.clients(), r.projects(), r.runs(), r.datasets(), r.audit(), r.setups(),
                v.checks(), v.findings(), v.rules());
    }
}
