-- A payer sent again (after a rejection, or a new licence after the old one expired; contract §17.2, 24.12.2026): the decided request
-- is reopened — a new conversation in Chatwoot — instead of a second row per payer. When it was reopened last; null — never.
ALTER TABLE umc.review_request ADD COLUMN reopened_at TIMESTAMPTZ;
