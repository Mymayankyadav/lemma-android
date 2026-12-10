## A27 captures and A23 photo sharing

Branch `a27/captures-share` starts at Android `8154113c78bec6326d642c1c2545574da52096cf`. The existing card capture uses an explicit first-party App Link to the workspace MainActivity. Capacitor delivers it to Core through getLaunchUrl on cold start and appUrlOpen on warm start. Contract C will use that entry for the editable card and note drafts. The owner confirms in Core.

A23 already stages the previewed text and a copy of the prepared JPEG behind its one-use foreground request. The adapter looks up `ManualTabView.openCompanionHandoff(String, ByteArray)`. Kit `03b8c58` lacks that entry. B41 owns the Kit implementation. Android coverage will exercise the share payload without adding a replacement Kit method.

Implementation and device verification are pending at this checkpoint.
