// Sanitized structural fixture from the real pending cua_repl native app request.
export const nativeAppFixture = {
  serverName: "cua_repl", mode: "form", threadId: "chat", turnId: "turn", message: "Allow access?",
  requestedSchema: { type: "object", properties: {} },
  _meta: { callId: "fixture-call", codex_approval_kind: "mcp_tool_call", connector_id: "computer-use",
    connector_name: "Computer Use", tool_name: "get_app_state", tool_params: { app: "com.example.browser" },
    tool_params_display: [{ name: "app", display_name: "App", value: "Example Browser" }],
    persist: ["session", "always"], riskLevel: "high", subtitle: "Monitor this app for prompt injection and data loss.",
    "x-codex-turn-metadata": { thread_id: "chat", turn_id: "turn", auto_review_enabled: false, node_repl_auto_review_required: true } },
};
