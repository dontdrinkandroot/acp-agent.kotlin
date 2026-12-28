# session-lifecycle Specification

## Purpose

Lets an IDE open, list, restore and end conversations with the agent, and keeps each
conversation's state durable across agent and IDE restarts.

## Requirements

### Requirement: A new session has a minted id and is tracked as open
`session/new` SHALL answer with a session id of the form `sess_` + 16 lowercase hex digits,
and the session SHALL be tracked as open in the running process until it ends.

#### Scenario: New session id shape
- **WHEN** the client sends `session/new` with a usable cwd
- **THEN** the response carries a session id matching `sess_[0-9a-f]{16}`

#### Scenario: A new session appears as open in the session list
- **WHEN** a session was created in this process and `session/list` is called for its cwd
- **THEN** its entry carries `_meta: {"net.dontdrinkandroot/active": true}`

### Requirement: The session cwd must be a usable directory
`session/new`, `session/load` and `session/resume` SHALL refuse a cwd that is not an
absolute path to an existing directory with the invalid-params error (`-32602`), before a
session exists or is restored. The cwd SHALL be kept verbatim - no canonicalization, no
symlink folding - because it is the session's identity.

#### Scenario: Missing directory is refused
- **WHEN** `session/new` names a cwd that does not exist, is a regular file, or is relative
- **THEN** the request fails with `-32602` and no session record is written

#### Scenario: An unparseable path is a clean refusal
- **WHEN** the cwd string cannot be parsed as a path at all
- **THEN** the request fails with `-32602` naming the cwd, not with an internal error

#### Scenario: Restore checks the cwd after the record lookup
- **WHEN** `session/load` names an unknown session id and an unusable cwd
- **THEN** the refusal is the unknown-session one, because the record lookup runs first

#### Scenario: Two spellings of one directory are not folded
- **WHEN** a session is loaded with a cwd that resolves to the same directory through a symlink but differs textually
- **THEN** the load is refused as a cwd mismatch

### Requirement: An ended session refuses further work
After `session/delete` or `session/close`, further `session/prompt`, `session/set_mode`,
`session/set_model` and `session/set_config_option` requests SHALL be refused with `-32002`
(resource not found). `session/close` SHALL succeed with an empty response for any id,
including one the process no longer tracks (closed, deleted or never known), without touching
session state; `session/delete` SHALL stay idempotent for any valid id.

#### Scenario: Prompt after delete is refused
- **WHEN** a client deletes an active session and then sends `session/prompt` to it
- **THEN** the request fails with `-32002`, reaches no model and writes no record

#### Scenario: Closing twice succeeds
- **WHEN** `session/close` is sent for a session the process still tracks but already closed
- **THEN** the request succeeds without side effects

#### Scenario: Close of a session the process no longer tracks
- **WHEN** `session/close` names a session id this process does not track
- **THEN** the request succeeds with an empty response and no session is created or changed

### Requirement: The session record holds the conversation's durable state
One JSON file per session SHALL hold the conversation history in the Responses wire dialect,
the mode, the title, the model, the reasoning effort, the provider selection, the plan, the
terminal outcome of every tool call and the compaction state. A tool output carrying media
SHALL be stored in its array wire form, including the delivered media, and restore
byte-identically. Reasoning items SHALL NOT be persisted.

#### Scenario: Record round-trip
- **WHEN** a turn that used a tool completes and the record is read back
- **THEN** history, mode, title, model, reasoning, provider, plan, tool outcomes and the compaction state are restored

#### Scenario: A media result round-trips

- **WHEN** a turn whose tool result carried an image completes and the record is read back
- **THEN** the record holds the array `output` with the same `input_image` part, and the restored request replays it
  unchanged

#### Scenario: Reasoning never reaches disk
- **WHEN** a turn streamed reasoning items and the record is written
- **THEN** the record's history holds no reasoning item

#### Scenario: Records from an older dialect still decode

- **WHEN** a record without the provider, tool-outcome or compaction fields is loaded
- **THEN** it decodes and replays, with absent outcomes treated as completed

### Requirement: The record is persisted at every durable point

Once a session has a user message, the agent SHALL persist it after every completed turn, every
mode, model, reasoning or provider change, every executed or denied tool call, an interrupted
turn, `session/close` and shutdown. Before the first user message no record SHALL be written;
existing records are never removed. A failed write SHALL be logged and SHALL NOT fail the turn
or the request.

#### Scenario: An interrupted turn is persisted
- **WHEN** `session/cancel` cancels a running turn, or the client closes stdin mid-turn
- **THEN** the record holds the user message, the partial reply and every applied tool call

#### Scenario: Tool effects survive a crash mid-turn
- **WHEN** the agent dies after a tool call was executed but before the turn ended
- **THEN** the last persisted record already contains that tool call's result

#### Scenario: A delete is never resurrected by an in-flight write
- **WHEN** `session/delete` arrives while a persist is running
- **THEN** the record stays deleted afterwards

#### Scenario: Persistence failures do not fail the turn
- **WHEN** the record cannot be written
- **THEN** the turn completes and the failure is reported on stderr only

#### Scenario: A session without a user message writes no record

- **WHEN** a session is created, its mode or model is changed, and it is closed or the agent
  shuts down without a prompt
- **THEN** no session record exists

#### Scenario: Early changes survive the first prompt

- **WHEN** the mode or model changes before the first user message and a prompt follows
- **THEN** the persisted record carries the changed selection

### Requirement: Record writes are atomic and sweep crash orphans
A record SHALL be written to a temporary file and moved over the target. Temp files
matching the session temp naming and older than one hour SHALL be swept during `save` and
`list`, at most once per hour; fresh temp files, symlinks and other names SHALL be left
untouched.

#### Scenario: A crashed write leaves no permanent debris
- **WHEN** a `session-*.tmp` file older than one hour is present in the sessions directory and a save runs
- **THEN** the stale temp file is removed and the record is written normally

#### Scenario: A concurrent writer's fresh temp survives
- **WHEN** a sweep runs while another process's temp file was just created
- **THEN** that temp file is not removed

#### Scenario: The sweep is throttled
- **WHEN** many saves run within one hour
- **THEN** the directory is scanned once, not once per save

### Requirement: Client-supplied session ids are validated before any file access
`session/load`, `session/resume` and `session/delete` SHALL reject an id that is not
`sess_` + 16 lowercase hex digits with the invalid-params error before the id reaches the
filesystem.

#### Scenario: A traversal-shaped id is refused
- **WHEN** `session/load` names an id containing `..`, `/` or an otherwise invalid shape
- **THEN** the request fails with `-32602` and no file is read

#### Scenario: Deleting an unknown id succeeds
- **WHEN** `session/delete` names a well-formed id with no record
- **THEN** the request succeeds

### Requirement: Load replays the conversation before the response, resume does not
`session/load` SHALL deliver the replayed conversation to the client before the load
response is dispatched. `session/resume` SHALL restore the session without replaying.

#### Scenario: Updates arrive before the load returns
- **WHEN** a persisted session with a conversation is loaded
- **THEN** every replay update has already been delivered when the load response arrives

#### Scenario: Resume is silent
- **WHEN** the same session is resumed
- **THEN** no conversation update is delivered

### Requirement: Replay reproduces the conversation and its real outcomes

Replay SHALL render user text and media (image blocks for prompt images, a resource link for a
prompt PDF), agent text, each assistant tool call as a pending `tool_call`, each result as a
terminal `tool_call_update` with the recorded outcome, text and media, and the plan as its
update. Media blocks SHALL stay within the 4 MiB budget, omitting an image that does not fit
whole with a count note. Denied, disabled, unknown and failed calls SHALL replay as failed;
successful ones as completed.

#### Scenario: A denied call replays as failed
- **WHEN** a record holds a denied out-of-project read and an unknown tool call
- **THEN** both replay as `failed` with their denial text

#### Scenario: A successful plan call replays as completed
- **WHEN** a record holds a completed `update_plan` call
- **THEN** it replays as `completed` and the plan update follows

#### Scenario: An image result replays with its image block

- **WHEN** a record holding an image tool result is loaded
- **THEN** its terminal update carries the result text and the image block

#### Scenario: A native PDF result replays as a resource link

- **WHEN** a record holding a natively delivered PDF result is loaded
- **THEN** its terminal update carries the resource link, not the file bytes

#### Scenario: A prompt image replays with its image block

- **WHEN** a record holding a user prompt with an attached image is loaded
- **THEN** the replayed user chunks carry the text and an image block sharing one message id

#### Scenario: A prompt PDF replays as a resource link

- **WHEN** a record holding a prompt with a natively delivered PDF blob is loaded
- **THEN** its user chunk carries a resource link to the source URI, not the file bytes

#### Scenario: An image over the display budget is omitted with a note

- **WHEN** a record's media blocks exceed 4 MiB of base64 together
- **THEN** the replay omits the images that do not fit whole and a text block names the count omitted

#### Scenario: An unknown recorded outcome falls back to completed
- **WHEN** a record's outcome value is not `completed` or `failed`
- **THEN** the call replays as completed

#### Scenario: A captured item replays like its typed counterpart
- **WHEN** a history item was kept verbatim because it carries content the typed model does not cover
- **THEN** it replays exactly like the typed equivalent of its meaning

### Requirement: Restore refusals are distinct
`session/load` and `session/resume` SHALL answer `-32602` for an unknown id, a cwd that differs
from the record's, and an id that is already active in this process, and SHALL answer an
internal error for an unreadable or corrupt record. A refusal SHALL leave the record in place.

#### Scenario: Unknown id
- **WHEN** the client loads an id with no record
- **THEN** the answer is `-32602` naming the id

#### Scenario: Cwd mismatch
- **WHEN** the client loads a record with a different cwd than the record's
- **THEN** the answer is `-32602` naming both directories

#### Scenario: Double load
- **WHEN** the client loads a session that is already open in this process
- **THEN** the answer is `-32602` ("already active")

#### Scenario: Corrupt record
- **WHEN** the record file is not valid
- **THEN** the answer is an internal error naming the load failure

### Requirement: The session list filters, sorts and formats
`session/list` SHALL return the records whose cwd equals the requested cwd (all records when
no cwd is requested), most recently updated first, skipping unreadable records. `updatedAt`
SHALL be an RFC 3339 wall-clock timestamp with a numeric offset and always include seconds
and milliseconds.

#### Scenario: Filtering by cwd
- **WHEN** `session/list` is called with a cwd
- **THEN** only records of that cwd are returned

#### Scenario: Recency ordering
- **WHEN** several records exist
- **THEN** they are ordered by update time, newest first

#### Scenario: Timestamp shape
- **WHEN** the client reads `updatedAt`
- **THEN** it parses as an offset date-time whose instant equals the record's update time, with a numeric offset and no `Z`

#### Scenario: Corrupt records are skipped
- **WHEN** one record file is unreadable
- **THEN** the list returns the other records and logs the skip

### Requirement: The open-session marker tracks liveness only
Only sessions open in the running process SHALL carry the active `_meta` marker. Closing,
deleting or a failed load replay SHALL remove the marker and free the id for a later load.

#### Scenario: Close unmarks and frees the id
- **WHEN** one of two open sessions is closed
- **THEN** its entry loses the marker and the session can be loaded again

#### Scenario: A failed replay releases the session
- **WHEN** the load replay fails
- **THEN** the session is released and its resources are closed

### Requirement: The title is derived once and announced once
The title SHALL be derived from the first user message, trimmed and capped at 72 code
points (with a trailing ellipsis when cut). It SHALL be announced to the client exactly once
as a `session_info_update`, inside the prompt's own update stream.

#### Scenario: First prompt announces the title
- **WHEN** a fresh session's first prompt is sent
- **THEN** exactly one `session_info_update` with the derived title is delivered before the prompt response

#### Scenario: A restored title is not re-announced
- **WHEN** a session with a title is loaded and prompted again
- **THEN** no `session_info_update` is sent

#### Scenario: A record without a title announces at the next prompt
- **WHEN** a record with an empty title is restored and prompted
- **THEN** the derived title is announced then

#### Scenario: An empty first message still titles the session
- **WHEN** the first user message has no text
- **THEN** the title is `(empty message)`

### Requirement: Every assistant tool call is paired with a tool result
No history consumer - the model request, the load replay or the persisted record - SHALL
observe an assistant tool call without a matching result. A call left unanswered by an
interrupted turn SHALL be closed by a synthetic failed result stating that it was interrupted
and that effects may already be applied.

#### Scenario: A cancelled turn's dangling call is closed
- **WHEN** a turn is cancelled after a tool call but before its result
- **THEN** the next request, replay and record carry a synthetic failed result for that call

#### Scenario: A batch keeps its real results
- **WHEN** some calls of one assistant batch completed and one never answered
- **THEN** only the unanswered call is repaired, placed after the batch's present results

#### Scenario: A pair-complete history is unchanged
- **WHEN** every call already has a result
- **THEN** the repair is a no-op and is idempotent

#### Scenario: The stored history is not mutated
- **WHEN** the repaired view is read
- **THEN** the in-memory history still holds the unrepaired items

### Requirement: Delete removes the record and closes the session's resources
`session/delete` SHALL close the session's MCP connections and model client, remove the
record, and drop the session from the process's live set.

#### Scenario: Delete closes resources
- **WHEN** the client deletes an active session
- **THEN** its record is gone and its resources are closed

### Requirement: Sessions are scoped to the profile

`session/list`, `session/load`, `session/resume` and `session/delete` SHALL only see the
session records of the running process's profile. A session id of another profile SHALL be
treated as unknown: it is absent from the list, load and resume answer `-32602`, and delete
leaves its record untouched. Two profiles SHALL never share a record, even for the same cwd.

#### Scenario: The list shows only the own profile's sessions

- **WHEN** two processes with different profiles share a state home and one created a session
- **THEN** only that profile's `session/list` contains the session

#### Scenario: A foreign profile's session id is unknown

- **WHEN** a process loads or resumes a session id created under another profile
- **THEN** the request fails with `-32602` naming the session id as unknown

#### Scenario: Deleting a foreign profile's id leaves the record untouched

- **WHEN** a process deletes a session id created under another profile
- **THEN** the request succeeds and the other profile's record still loads

#### Scenario: Two profiles on one cwd stay isolated

- **WHEN** both profiles create sessions in the same cwd
- **THEN** each profile lists and loads only its own session

### Requirement: A session record has one live writer at a time
The agent SHALL take a writer lease naming its process - PID, process start time and boot id - when it creates, loads or resumes a session, and SHALL release its own lease on close, delete, a failed load or a failed replay. While another live process holds the lease, `session/load` and `session/resume` SHALL answer `-32600` with `data.reason: "thread_active_writer"`, `data.sessionId` and a message naming the holding process, leaving the record unchanged.

#### Scenario: A second process cannot load a held session
- **WHEN** one agent process holds a session and a second process loads it
- **THEN** the load answers `-32600` with `data.reason: "thread_active_writer"` naming the holder's PID, and the record is byte-identical afterwards

#### Scenario: A held session cannot be resumed either
- **WHEN** a second agent process resumes a session another live process holds
- **THEN** the resume answers `-32600` with `data.reason: "thread_active_writer"`

#### Scenario: The refusal needs no client declaration
- **WHEN** a client that declared no extra capabilities in `initialize` loads a held session
- **THEN** the load answers `-32600` with `data.reason: "thread_active_writer"`

#### Scenario: Close releases the session
- **WHEN** the holder closes the session and another process loads it
- **THEN** the load succeeds and reads the holder's last persisted state

#### Scenario: Delete releases the session
- **WHEN** the holder deletes the session
- **THEN** its lease is gone

#### Scenario: A failed load releases what it took
- **WHEN** a load fails after taking the lease
- **THEN** a later load of that session is not refused for an active writer

### Requirement: A lease that cannot be taken refuses the open
When the agent cannot write or lock a session's lease, creating, loading, resuming or working on the session SHALL fail with an error naming the path instead of serving the session unguarded.

#### Scenario: An unwritable lease refuses the load
- **WHEN** the session's lease cannot be written and the client loads the session
- **THEN** the load fails naming the path and no session runs

### Requirement: Work on a session held by another process is refused
When a live session's writer lease is held by another live process, `session/prompt`, `session/set_mode`, `session/set_model` and `session/set_config_option` SHALL answer `-32600` with `data.reason: "thread_active_writer"` and a message naming the holder. A refused request SHALL reach no model, and the session SHALL NOT write its record.

#### Scenario: A refused prompt reaches no model
- **WHEN** a live session's lease is held by another live process and the client sends `session/prompt`
- **THEN** the prompt answers `-32600` with `data.reason: "thread_active_writer"`, no model is called and the record is unchanged

#### Scenario: A refused mode change is not persisted
- **WHEN** a live session whose lease another live process holds receives `session/set_mode`
- **THEN** the request answers `-32600` with `data.reason: "thread_active_writer"` and the record is unchanged

#### Scenario: No write after losing the lease
- **WHEN** a running turn tries to persist while the session's lease names another live process
- **THEN** the record is not written

### Requirement: A missing, corrupt or dead writer frees the session
A lease SHALL be stale when its process no longer exists, when its PID now names a process with a different start time, when it was taken in another boot, or when it cannot be decoded. A record without a lease, or with a stale lease, SHALL NOT block a load, resume or work; the next open SHALL claim the session.

#### Scenario: A dead holder frees the session
- **WHEN** the process that held a session's lease no longer exists and another process loads that session
- **THEN** the load succeeds and reads the holder's last persisted state

#### Scenario: A reused PID does not block
- **WHEN** a lease names a live PID with a different process start time
- **THEN** the lease is stale and the load succeeds

#### Scenario: A lease from another boot is stale
- **WHEN** a lease carries another boot id
- **THEN** the lease is stale and the load succeeds

#### Scenario: A corrupt lease is replaced
- **WHEN** the lease file cannot be decoded and a process loads the session
- **THEN** the load succeeds and holds the session

#### Scenario: A record without a lease is claimed
- **WHEN** a record has no lease file and a process loads it
- **THEN** the load succeeds and a second process loading the same session is refused with `-32600`
