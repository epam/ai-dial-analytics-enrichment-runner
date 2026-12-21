## ADDED Requirements

### Requirement: The heap is sized from the container, and exhausting it ends the process

The container image SHALL launch the JVM with a maximum heap of 75% of the container's memory, and SHALL make it
exit on its first `OutOfMemoryError`. Each default SHALL apply only when `JAVA_OPTS`, `JAVA_TOOL_OPTIONS` and
`JDK_JAVA_OPTIONS` leave that setting unset. The JVM's own default heap is a quarter of the container. The
percentage is of the memory the JVM detects, which is the node's when the container has no memory limit, so a
deployment SHALL give the container one.

#### Scenario: The image defaults the heap to most of the container

- **GIVEN** the image run in a container limited to 1 GiB with no JVM options set
- **WHEN** the runner starts
- **THEN** its maximum heap is about 768 MiB rather than the JVM's default of 256 MiB

#### Scenario: An operator's heap setting wins

- **GIVEN** `JAVA_OPTS` setting `-Xmx512m`, or any of the three variables setting `MaxRAMPercentage`
- **WHEN** the runner starts
- **THEN** the image adds no heap setting of its own, and the operator's setting is in force

#### Scenario: Exhausting the heap ends the process

- **GIVEN** the image run with no JVM options set
- **WHEN** an allocation fails for lack of heap
- **THEN** the process exits rather than continuing with threads that died mid-task, and the orchestrator
  restarts it

### Requirement: Source rows are parsed as they arrive

The runner SHALL parse the scan, group-row and trial-input responses from ADAS as their bodies arrive. It SHALL NOT
first copy a body into a string or a byte array. A source page's rows are the largest bodies the runner receives,
and holding a copy of the text beside the parsed rows doubles the heap a page costs.

#### Scenario: A scan page is not held twice

- **GIVEN** a scan page of rows whose bound inputs are large
- **WHEN** the runner reads it
- **THEN** the page is parsed from the response stream, and no string or byte array of the whole body is created

#### Scenario: A malformed page fails the read as before

- **GIVEN** an ADAS scan response whose body is not valid JSON of the documented shape
- **WHEN** the runner parses it as it streams in
- **THEN** the read fails as it did when the body was buffered first, the cursor does not move, and no part of
  the body reaches the log
