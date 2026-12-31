-- Only the first committed step of a turn carries the decision. Keep legacy tool results intact.
ALTER TABLE agent_history ADD COLUMN turn_message JSON NULL;
