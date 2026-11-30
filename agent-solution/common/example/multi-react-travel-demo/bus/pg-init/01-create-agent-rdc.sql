-- RDC (registry-discovery-center) uses its own database in the same PostgreSQL
-- instance that hosts the relay's outbox/inbox ('agentbus'). Single credential
-- pair (agentbus/agentbus) keeps the demo config minimal.
CREATE DATABASE agent_rdc OWNER agentbus;
