-- Run once before deploying AgentScope Java 2.0.5 to an existing database.
ALTER TABLE agentscope_session
    ADD COLUMN version BIGINT NOT NULL DEFAULT 0;
