from app.audit_context import normalized_audit_action


def test_saved_message_read_is_not_classified_as_add():
    assert normalized_audit_action("conversation_saved_messages_viewed") == "OTHER"


def test_saved_message_mutation_remains_add():
    assert normalized_audit_action("message_saved") == "ADD"


def test_read_suffix_takes_precedence_over_mutation_resource_tokens():
    assert normalized_audit_action("saved_message_viewed") == "OTHER"


def test_request_context_middleware_keeps_correlation_id_available_after_call_next():
    import asyncio
    from types import SimpleNamespace

    from app.audit_context import get_audit_request_context
    from app.main_postgres import audit_request_context_middleware

    request = SimpleNamespace(
        headers={"x-correlation-id": "test:boundary-correlation-123", "user-agent": "LifeLink test"},
        client=SimpleNamespace(host="192.0.2.10"),
        state=SimpleNamespace(),
    )

    async def downstream(current_request):
        assert current_request.state.correlation_id == "test:boundary-correlation-123"
        assert get_audit_request_context().correlation_id == "test:boundary-correlation-123"
        return "downstream-response"

    result = asyncio.run(audit_request_context_middleware(request, downstream))

    assert result == "downstream-response"
    # Outer exception/activity audit middleware runs after call_next returns,
    # so the normalized value must remain on request.state after context reset.
    assert request.state.correlation_id == "test:boundary-correlation-123"
    assert get_audit_request_context().correlation_id is None
