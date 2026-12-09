# Spec Delta

## MODIFIED Requirements

### Requirement: The command runs through a shell in the session cwd

`bash` SHALL run its command through `/bin/sh` in the session's working directory as one shell
string, and SHALL report the exit code together with the captured output. The command's
environment SHALL be the set the inner sandbox composes, or the agent's own environment when the
inner sandbox is disabled.

#### Scenario: A command sees the session directory

- **WHEN** `bash` runs a command that prints its working directory
- **THEN** the output is the session cwd

#### Scenario: The exit code is reported

- **WHEN** a command exits non-zero
- **THEN** the result reports the failure and the exit code

### Requirement: A command is killed with its whole process tree after the timeout

A command SHALL be terminated when it exceeds the configured timeout (`tools.bash.timeoutSeconds`,
1 to 3600 seconds), killing the entire process tree rather than only the shell, the sandbox
process included.

#### Scenario: A hanging command is stopped

- **WHEN** a command runs longer than the configured timeout
- **THEN** it and its children are killed and the tool reports a timeout failure

#### Scenario: A child of the shell is killed too

- **WHEN** the shell spawned a long-running child
- **THEN** the child is terminated as well

#### Scenario: The sandbox process dies with the command

- **WHEN** a sandboxed command is killed on timeout or cancellation
- **THEN** no sandbox process outlives it
