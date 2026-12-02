# Spec Delta

## MODIFIED Requirements

### Requirement: The generic file tools cannot write the configuration file

The configuration file SHALL be refused to `write_file`, `edit_file` and `delete_file` and as a
move source or destination, so a rejected change cannot be re-applied without the dedicated tools'
permission prompt. It SHALL remain readable, listable and searchable unless a project rule hides
it. Unknown entry fields SHALL round-trip untouched through the dedicated tools.

#### Scenario: A rejected create cannot be re-applied through edit_file

- **WHEN** a `create_run_config` was rejected and the model tries `edit_file` or `write_file` on the file
- **THEN** the file tool refuses, naming the exclusion rule

#### Scenario: The configuration file is readable

- **WHEN** `read_file` names the configuration file
- **THEN** its content is returned, because reading it is not a way around the dedicated tools

#### Scenario: A project rule may hide the file from the model

- **WHEN** a project rule excludes the configuration file on the read axis
- **THEN** the generic tools omit it from listings and searches, while the dedicated tools keep reading and writing it

#### Scenario: The dedicated tools bypass the policy

- **WHEN** a project rule hides the file and a run-configuration tool is called
- **THEN** the call reads or writes the file directly and succeeds

#### Scenario: Unknown fields survive a write

- **WHEN** an entry carries a field the agent does not model and the entry is updated
- **THEN** the field is still present afterwards
