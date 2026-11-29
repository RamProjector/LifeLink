from app.audit_context import normalized_audit_action


def test_saved_message_read_is_not_classified_as_add():
    assert normalized_audit_action("conversation_saved_messages_viewed") == "OTHER"


def test_saved_message_mutation_remains_add():
    assert normalized_audit_action("message_saved") == "ADD"


def test_read_suffix_takes_precedence_over_mutation_resource_tokens():
    assert normalized_audit_action("saved_message_viewed") == "OTHER"
