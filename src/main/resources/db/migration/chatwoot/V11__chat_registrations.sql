-- Registrations for course dates that reached the managers through the chat (education/plan.md §4): the request was moved to the
-- training centre, assigned and got the registration's note — once per registration.
CREATE TABLE chatwoot.chat_registration (
    registration_id UUID PRIMARY KEY,
    user_id         UUID        NOT NULL,
    conversation_id BIGINT      NOT NULL,
    routed_at       TIMESTAMPTZ NOT NULL DEFAULT now()
);

CREATE INDEX idx_chat_registration_user ON chatwoot.chat_registration (user_id);
