# Sessions

## What a session is

A session is one conversation between a user and an agent. On disk it is the
folder `<data-dir>/sessions/<id>/`:

| File | Holds |
| ---- | ----- |
| `events.jsonl` | event log, one JSON `AgentEvent` per line. |
| `session.json` | metadata: session title, model selection. |

The two files are the single source of truth. Nothing lives in memory between runs: a prompt
loads the agent from the log, runs it, and drops it again.

A session's `status` is `running` while this server executes a run on it (e.g prompt, compaction) and `idle` otherwise.

Every graceful end of a run leaves the log settled. Killing the server mid-run is the one
way to leave a log unsettled. Before serving one session's log or detail, or acting on it,
the server settles it on disc. The session list settles nothing.

The server rings `GET /v1/changes` on change. A client refetches the full log on every ring.

## Lifecycle by example

A user opens a project, creates a session over the `coder` harness, and works:

1. **Prompt** "Add a test for the parser". The run's settings travel with the prompt. The server tries to resolve Markdown image links in the prompt: it loads the linked media and stores it as base64, as part of the prompt, in the session log. The run ends gracefully when there are no more tool calls (`completed`), the turn budget ends it (`turns_exhausted`), or an LLM call fails terminally (`error`).
2. **Stop** while the agent is still running `./gradlew test`. The running command gets a [chance to clean up](execution-environment.md), its call is answered with an error saying a user stopped the run, the run records `stopped`, and the log ends up settled.
3. **Retry** after a run ended `error` (the router was down). The session goes back to exactly the state it was in before the failed LLM call was attempted. The call is made again with the same settings.
4. **Rewind** to before "Add a test for the parser" because the approach was wrong. That prompt and every event after it are deleted from the log. The workspace is not rewound. A rewind cuts from a user message; naming any other event is rejected.
5. **Kill** the server mid-run. Nothing gets to finish: the log is left in an incomplete state. The next read of the session repairs and settles it.
6. **Compact** once the conversation has grown too long. The model writes a summary of the conversation so far, which is appended to the log as `context_compacted`. From then on the model sees that summary in place of everything before it.
7. **Delete** once the session is no longer needed. The session's folder is removed.
8. **Expire** once the session's whole tree has gone unused for the retention period (`SESSION_RETENTION` in the server's `storage` package); the next server start deletes the tree. Unused means that none of the tree's log files was modified.

Any input while a run is in flight, or a rewind, retry or compaction while any run in the
session's tree is in flight, is refused.

## Parent and subagent sessions

An agent whose harness declares `subagents` can spawn children. A child is a
full session: its own log, readable, renameable and promptable by ID.

- The parent's log records each spawn as `subagent_spawned`.
- The child's `session_started` records the parent's session ID and the settings it was spawned with.
- The child's model selection starts as those settings. It can be changed independently from the parent; the parent's next prompt to the child runs with the changed selection.
- The child's response carries information about its latest context window utilisation.
- Rewind cascades. A deleted `subagent_spawned` on rewind deletes that child and its subtree. A deleted `prompt_subagent` call cuts the child's log back to before the run it drove.
- Stop cascades down, not up: stopping the parent stops its children's runs; stopping a child ends only that run, and the parent sees the stop as a tool result error.
