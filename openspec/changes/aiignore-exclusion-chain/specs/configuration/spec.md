# Spec Delta

## MODIFIED Requirements

### Requirement: The project overlay may only extend permissions

`<launch cwd>/.ai/ddr-acp-agent.json` SHALL be read at startup and MAY contain only
`permissions.*`. Any other key SHALL fail startup with a message saying where it belongs, and an
unknown key SHALL fail as well. The directory lists SHALL be unioned with the global lists;
`unlistedPaths` SHALL replace the global value. Every named directory SHALL be absolute, shall
not be `/`, and SHALL exist, or startup fails.

#### Scenario: The overlay adds a directory

- **WHEN** the project file lists an extra readable directory
- **THEN** that directory is trusted for the session without changing the global file

#### Scenario: A non-permission key is refused

- **WHEN** the project file sets a tool or model setting
- **THEN** startup fails naming the key and its home

#### Scenario: An unknown key is refused

- **WHEN** the project file carries a key the overlay does not define
- **THEN** startup fails

#### Scenario: A missing directory fails

- **WHEN** the project file names a directory that does not exist
- **THEN** startup fails naming the path, because the file belongs to this checkout

#### Scenario: The overlay is read from the launch directory only

- **WHEN** a session is opened on a different directory than the agent was launched in
- **THEN** the launch directory's overlay applies and the session directory's is not read

#### Scenario: The overlay is a file-tool exclusion

- **WHEN** the model tries to write, delete or move the overlay file
- **THEN** the file tools refuse it, so a grant cannot be re-applied or withdrawn without the user

#### Scenario: The overlay file is readable

- **WHEN** the model reads the overlay file
- **THEN** its content is returned, because reading a grant file bypasses no prompt

#### Scenario: A widened tier can pull in a chain root

- **WHEN** the overlay adds a readable directory that contains the session cwd
- **THEN** that directory's `.aiignore` joins the cwd's exclusion chain, because widening trust widens the chain
