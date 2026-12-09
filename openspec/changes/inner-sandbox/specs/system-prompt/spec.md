# Spec Delta

## ADDED Requirements

### Requirement: The command view is stated in one line

Unless the agent was started with `--no-inner-sandbox`, the prompt SHALL state in one line that
shell commands reach the working directory, the trusted paths and the tool caches, with a private
home that holds no host files and no host-private paths. It SHALL name no mechanism, helper, mount
operation or hidden path, and SHALL state nothing when the flag is given.

#### Scenario: A configured sandbox is stated

- **WHEN** the agent was not started with `--no-inner-sandbox`
- **THEN** the prompt carries one line saying that shell commands see the working directory, the
  trusted paths and the tool caches

#### Scenario: A disabled sandbox is not stated

- **WHEN** the agent was started with `--no-inner-sandbox`
- **THEN** the prompt carries no such line, because it would be false

#### Scenario: No mechanism is named

- **WHEN** the line is rendered
- **THEN** it names neither the sandbox helper, a mount operation, nor a list of hidden paths

#### Scenario: The line does not drift

- **WHEN** a rule file is edited between two turns
- **THEN** the line stays byte-identical, because it restates no rule
