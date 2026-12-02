# Spec Delta

## MODIFIED Requirements

### Requirement: Excluded files are announced with their escape hatch

The prompt SHALL state the exclusion mechanism and give one escape hatch per policy file. It SHALL
name no rule, no chain root or list of the files in force and never a refusal, and it SHALL render
unconditionally and stay byte-identical across rule-file edits. The stated mechanism SHALL be
complete enough to explain a refusal: an excluded directory keeps its content out of reach, so a
nearer rule re-admitting a child of it does not lift the exclusion.

#### Scenario: Exclusions are announced

- **WHEN** the prompt is assembled
- **THEN** it states that a rule file governs its own directory's contents, that the chain runs from
  the outermost trusted directory to the judged path's parent, that the nearest deciding rule wins
  and within one file the last matching line does, that `!pattern` re-admits, that a rule below an
  excluded directory cannot lift it, that a rule never applies to its own directory, that a path
  outside every trusted directory has no project rules, and that an edit applies from the next turn
  - all without naming a rule

#### Scenario: One escape hatch per policy file

- **WHEN** the prompt describes the policy files
- **THEN** it says `.aiignore` is never writable and is edited by the user, `.ai/run.json` is managed by the
  run-configuration tools, and `.ai/ddr-acp-agent.json` is edited by hand

#### Scenario: No rule is named, not even a code default

- **WHEN** the prompt is assembled
- **THEN** `.env*.local` and every project pattern are absent, so only a tool call's refusal names the deciding rule

#### Scenario: The section renders unconditionally

- **WHEN** a session has no rule files at all
- **THEN** the mechanism section still renders, because it depends on no rule set

#### Scenario: A rule-file edit leaves the prefix byte-identical

- **WHEN** an `.aiignore` is edited between turns
- **THEN** the rebuilt prompt is byte-identical, because it names neither a rule nor a chain file's location

#### Scenario: A broken rule file surfaces in the call, not the prompt

- **WHEN** a rule file cannot be parsed
- **THEN** the prompt renders unchanged and the failing tool call names the file and line
