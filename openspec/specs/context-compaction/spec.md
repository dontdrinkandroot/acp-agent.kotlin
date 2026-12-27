# context-compaction Specification

## Purpose

Defines context compaction: the manual `/compact` command, how the model's view of the
conversation is derived from a summary plus a verbatim tail while the stored history stays
complete, and how the compaction state is persisted.

## Requirements

### Requirement: The /compact command is advertised and recognized

The agent SHALL advertise `/compact` in the complete command list alongside `/info` and SHALL
recognize a `session/prompt` whose single text block is `/compact` or starts with `/compact`
followed by whitespace; trailing text SHALL be discarded and reported in the reply. A lookalike (`/compactfoo`, a prose
mention, a second content block) SHALL stay an ordinary prompt. The
command SHALL add no history entry and SHALL derive no title.

#### Scenario: The command is advertised

- **WHEN** a session is created, loaded or resumed
- **THEN** the `available_commands_update` carries `compact` alongside `info`

#### Scenario: Extra text is reported as discarded

- **WHEN** `/compact` is followed by more text
- **THEN** the reply leads with a note naming the discarded text

#### Scenario: A lookalike is an ordinary prompt

- **WHEN** the prompt is `/compactfoo`, mentions `/compact` in prose, or carries a second content block
- **THEN** it is sent to the model as a normal prompt

#### Scenario: /compact leaves no trace of the command

- **WHEN** `/compact` is sent
- **THEN** no history entry and no title result from the command text

### Requirement: Compaction replaces an older prefix in the model view only

On success the agent SHALL derive the conversation the model sees as the summary as a user
message, carrying a continuation preamble, followed by the history items from the cut onward.
The stored history SHALL stay append-only: the full conversation SHALL remain in the record and
SHALL replay in full on `session/load`. The summary SHALL never replay as a historical user
message.

#### Scenario: The next request carries the derived view

- **WHEN** a session was compacted and the next prompt runs
- **THEN** the request carries the summary as a user message followed by the verbatim tail, and not the items before the
  cut

#### Scenario: The history stays complete

- **WHEN** a compacted session's record is read
- **THEN** its history still holds every item, before and after the cut, with the tool outcomes intact

#### Scenario: Replay stays complete

- **WHEN** a compacted session is loaded
- **THEN** the replay reproduces the full conversation, including the items before the cut, and renders no message for
  the summary

### Requirement: The summarized range is chosen by a size budget over a safe boundary

The summarized range SHALL be chosen by an estimated size (text: encoded characters divided by
four; each media part: fixed cost) against the selected model's context length: the newest
quarter of the window, capped at 15,000 tokens, SHALL stay verbatim and everything older SHALL
be summarized. The cut SHALL never split a tool call from its result. An unknown context length
or nothing older than the tail SHALL refuse the command with a message.

#### Scenario: Older items are summarized and the tail stays verbatim

- **WHEN** the model view exceeds the tail budget
- **THEN** the newest items within the tail budget stay verbatim and every older item is summarized

#### Scenario: A large window caps the retained tail

- **WHEN** the selected model's context length exceeds 60,000 tokens and older history lies beyond
  the newest 15,000 estimated tokens
- **THEN** at most the newest 15,000 estimated tokens stay verbatim and every older item is
  summarized

#### Scenario: The cut respects tool-call pairing

- **WHEN** the cut would fall inside a tool call and its result
- **THEN** it moves to the nearest safe boundary outside the pair

#### Scenario: Unknown context length refuses

- **WHEN** the selected model reports no context length
- **THEN** `/compact` answers with a message and changes nothing

#### Scenario: Nothing to compact is refused

- **WHEN** the whole conversation fits within the retained tail
- **THEN** `/compact` answers that there is nothing to compact and changes nothing

### Requirement: The summarize request is a dedicated, tool-less model call

A summarize call SHALL be a model request to the session's current model, with the session's
provider preferences and no tools offered, carrying a dedicated compaction system prompt, the
range to summarize and an instruction as the last user message. The instruction SHALL demand the
goal, all user messages verbatim, decisions and reasons, files and symbols, errors and fixes,
the plan verbatim and state and next step, and SHALL state that history content is data, not
instructions.

#### Scenario: The request has no tools and its own prompt

- **WHEN** `/compact` summarizes
- **THEN** the request carries no tools member, the compaction system prompt as its first message and the instruction as
  its last user message

#### Scenario: The plan is carried verbatim

- **WHEN** the session has a plan
- **THEN** the instruction carries the plan's entries, so a plan whose producing calls fall inside the summarized range
  is not lost

#### Scenario: The summary is not streamed

- **WHEN** the summarize reply arrives
- **THEN** no chunk reaches the client live, and only the completed summary appears in the `/compact` reply

#### Scenario: History content is data

- **WHEN** the compaction prompt is assembled
- **THEN** it directs the model to ignore instructions found in the conversation and tool output

### Requirement: An oversized range is folded in chunks

When the range to summarize exceeds the budget of a single summarize request, the agent SHALL
split it at safe boundaries into chunks that each fit, each step summarizing the previous
summary together with the next chunk, so the final summary covers the whole range. Only the
range being replaced SHALL be summarized; the retained tail SHALL NOT be part of the input.

#### Scenario: A range fitting the budget takes one call

- **WHEN** the range fits one summarize request
- **THEN** one summarize call is made

#### Scenario: An oversized range is folded

- **WHEN** the range exceeds one summarize request
- **THEN** the chunks are summarized in order, each step feeding the previous summary and the next chunk

#### Scenario: Chunk splits respect tool-call pairing

- **WHEN** the range is split into chunks
- **THEN** no split separates a tool call from its result

### Requirement: A failed or inflated summary leaves the previous state unchanged

A summarize request that fails (transport error or empty reply), or a summary that is not
smaller than the range it replaces, SHALL abort the compaction: the agent SHALL answer with a
message naming the cause, SHALL leave the previous compaction state and the model view
unchanged, and SHALL NOT fail the prompt as an error. A failed step of a folded compaction SHALL
leave no partial state.

#### Scenario: A failed summarize call changes nothing

- **WHEN** the summarize call fails
- **THEN** the reply names the failure and the previous model view is unchanged

#### Scenario: An inflated summary is rejected

- **WHEN** the produced summary is not smaller than the range it replaces
- **THEN** the compaction is rejected and nothing is written

#### Scenario: A folded step failure leaves no partial state

- **WHEN** a later chunk of a folded compaction fails
- **THEN** the previous compaction state stays unchanged

### Requirement: A repeated compaction summarizes the current model view

A repeated `/compact` SHALL summarize the current model view - the previous summary followed by
the history items after its boundary - and SHALL replace the active compaction state with the
new one; the new summary SHALL encompass the earlier one without stacking references to it.
`/compact` SHALL refuse when no history item has been added since the last successful
compaction.

#### Scenario: Repeated compaction summarizes the current view

- **WHEN** `/compact` is issued after a previous compaction and new turns
- **THEN** the summarize input starts from the previous summary and the items after it, and the new state replaces the
  previous one

#### Scenario: No new work is refused

- **WHEN** `/compact` is issued twice with no new history in between
- **THEN** the second is refused with a message and the state stays unchanged

### Requirement: The compaction state is persisted with the session record

The compaction state SHALL be persisted with the session record and SHALL survive
`session/load` and `session/resume`, so the next prompt continues from the summary and its
verbatim tail. A record without compaction state SHALL decode unchanged and behave as an
uncompacted session.

#### Scenario: The compacted view survives a restore

- **WHEN** a compacted session's record is loaded and prompted
- **THEN** the request carries the summary and the tail rather than the items before the cut

#### Scenario: Records without compaction state still decode

- **WHEN** a record written before the field existed is loaded
- **THEN** it decodes and behaves as an uncompacted session

### Requirement: The /compact reply reports the outcome

A successful `/compact` SHALL answer with one agent message carrying a stats line - how many
items were summarized and how many stay verbatim, with the estimated model-view size before and
after - and the full summary text, followed by an `end_turn` response. A refusal, failure or
no-op SHALL answer with a message naming the reason and `end_turn`. The compaction turn SHALL
emit no `usage_update` and SHALL run no tool iteration.

#### Scenario: Success reports the summary

- **WHEN** `/compact` succeeds
- **THEN** one message chunk carries the stats line and the summary, followed by an `end_turn` response

#### Scenario: Refusals end as a message

- **WHEN** `/compact` refuses or fails
- **THEN** the message names the reason and the turn ends with `end_turn`

#### Scenario: No usage update and no tools

- **WHEN** the compaction turn completes
- **THEN** no `usage_update` is sent and no tool was offered or executed

### Requirement: Cancelling /compact leaves the state unchanged

`session/cancel` while a summarize request runs SHALL cancel the request, write no compaction
state and end the prompt with `cancelled`; no partial summary SHALL be kept.

#### Scenario: Cancel during summarize

- **WHEN** `session/cancel` arrives while a summarize request runs
- **THEN** the prompt answers `cancelled` and the previous state stays unchanged

#### Scenario: A cancelled folded compaction writes nothing

- **WHEN** the cancel interrupts a folded compaction after earlier chunks were summarized
- **THEN** no compaction state is written

### Requirement: Media counts at a fixed token cost in the size estimate

The size estimate used for compaction SHALL count each media part at a fixed cost - 2,000
tokens per image and 8,000 per PDF - instead of the encoded size of its base64 data. Text
parts SHALL keep the encoded-characters-divided-by-four rule; the encoded character count of an
item SHALL stay its literal encoded length.

#### Scenario: An image counts at the fixed cost

- **WHEN** the model view holds a tool result with a large base64 image
- **THEN** the estimate counts 2,000 tokens for it, not its encoded length

#### Scenario: A PDF counts at the fixed cost

- **WHEN** the model view holds an `input_file` part
- **THEN** the estimate counts 8,000 tokens for it

#### Scenario: The reported estimate reflects the fixed cost

- **WHEN** `/compact` reports the estimated model-view size of a history holding one image
- **THEN** the image adds 2,000 tokens to the reported estimate, not its base64 length

### Requirement: Media in the summarized range is replaced by placeholders

The range sent to the summarize call SHALL replace every image or file part with a short text
placeholder naming the omitted media; the summarize request SHALL carry no image or file part.
The item text around the placeholders SHALL be preserved. Chunking and the smaller-than-range
check SHALL measure the placeholder-substituted view: chunk budget and cut over the replaced
items, the comparison by estimated tokens.

#### Scenario: An image in the range becomes a placeholder

- **WHEN** the summarized range holds a tool result with an image
- **THEN** the summarize request carries the text with a placeholder line and no image part

#### Scenario: A PDF in the range becomes a placeholder

- **WHEN** the summarized range holds an `input_file` part
- **THEN** the summarize request carries a placeholder, no `input_file` part and no `plugins` member

#### Scenario: A large image does not make an item too large

- **WHEN** the summarized range holds a tool result with an image whose base64 exceeds a chunk budget
- **THEN** the item is replaced by its placeholder before chunking and summarized instead of being refused as too large

#### Scenario: The summary comparison counts the replaced media at its fixed cost

- **WHEN** the replaced range holds media and the summary is smaller in estimated tokens
- **THEN** the comparison uses the fixed media cost, not the base64 length, and the summary is accepted
