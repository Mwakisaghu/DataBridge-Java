package com.databridge.core.service;

import java.nio.file.Path;

/** The intake-by-template contract against the in-memory store. */
class TemplateIntakeTest extends TemplateIntakeContract {
    @Override
    protected Fixture fixture(Path tmp) {
        return Fixture.inMemory(tmp);
    }
}
