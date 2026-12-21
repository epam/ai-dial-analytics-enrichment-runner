#!/bin/bash
set -Ee

# If the environment variable `USE_SYSTEM_CA_CERTS` is set, the Docker container will automatically import
# mounted private or self-signed certificates during startup.
# The value of this variable can be any character or word. For example: 1, yes, true, YES, TRUE.
# Private or self-signed certificates must be mounted into the container in the /certificates/ directory.
if [ -x /__cacert_entrypoint.sh ]; then
  (/__cacert_entrypoint.sh)
fi

# Check if DEBUG_OPTS is set, if not, set it to an empty string
DEBUG_OPTS=${DEBUG_OPTS:-}

# Check if JAVA_OPTS is set, if not, set it to an empty string
JAVA_OPTS=${JAVA_OPTS:-}

# Heap defaults, each applied only when none of the three variables the JVM reads options from sets it already.
# The JVM's own maximum heap is a quarter of the container's memory, which one page of heavy rows can exhaust; the
# runner keeps no off-heap cache, so three quarters leave ample room for metaspace, thread stacks and buffers. An
# OutOfMemoryError ends the process rather than leaving it running with threads that died mid-task; the orchestrator
# restarts it. A heap dump on OutOfMemoryError is not an exit policy, so it keeps the exit default.
OPERATOR_JVM_OPTS="${JAVA_OPTS} ${JAVA_TOOL_OPTIONS:-} ${JDK_JAVA_OPTIONS:-}"
HEAP_OPTS=""
case "$OPERATOR_JVM_OPTS" in
  *-Xmx*|*MaxHeapSize*|*MaxRAMPercentage*|*MaxRAM=*) ;;
  *) HEAP_OPTS="-XX:MaxRAMPercentage=75.0" ;;
esac
case "$OPERATOR_JVM_OPTS" in
  *ExitOnOutOfMemoryError*|*CrashOnOutOfMemoryError*|*-XX:OnOutOfMemoryError*) ;;
  *) HEAP_OPTS="${HEAP_OPTS} -XX:+ExitOnOutOfMemoryError" ;;
esac

# Execute the Java application with the provided options, passing through any container CMD arguments. JAVA_OPTS
# comes last, so an operator's setting wins over a default even where the checks above did not recognise it.
exec java $HEAP_OPTS $DEBUG_OPTS $JAVA_OPTS -jar app.jar "$@"
