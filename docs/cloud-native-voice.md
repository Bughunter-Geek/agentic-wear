# Current live voice routes

Local tasks use native Codex App Server WebRTC voice. Dot calls use the selected/configured Dot's native Chrome call with Watch-owned microphone/speaker media. Ordinary cloud chats use the [scoped ephemeral Mac companion](cloud-voice-companion.md); they do not depend on a native Start voice chat button and do not implicitly start transcription/read-aloud. Dictation remains separate.

Enable Agentic Wear Cloud Receiver (Relay) in Chrome. For Dot, open your own Dot, end any current call and choose Connect this Dot; the companion's private target must match. Receiver absence, disabled state or unavailable selection is a setup failure, not evidence that a local Codex host lacks voice support. The watch shows route-specific guidance without guessing the exact setup cause.

During an ordinary cloud companion call, completed spoken user turns can be sent to the selected cloud chat as text, including casual remarks. The chosen chat keeps its model and settings. The companion has no inherited local tools. Hanging up leaves submitted messages in the chat and already-submitted work running. Check uncertain delivery before sending anything again.

Current user acceptance covers voice on the maintainer's setup. Other devices, interruption/handover/reconnect and network conditions remain limited-tester acceptance items. See PRIVACY.md for media and external processing.

Approval cards show the command, directory, rationale and scope, and can be answered on the Watch when **Settings → Approvals** allows controls. The companion bounds its inbound relay queue and frames large Unicode histories by bytes.
