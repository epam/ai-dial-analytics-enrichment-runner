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
#
# The JVM's own maximum heap is a quarter of the container's memory, which one page of heavy rows can exhaust. Most of
# the memory the JVM uses outside the heap (metaspace, code cache, thread stacks, the compiler's native memory) follows
# the classes loaded and the threads running, not the container: it is a few hundred MiB whatever the limit. Only the
# collector's own structures grow with the heap, by a few percent of it. So the maximum heap is the container's memory
# limit less a reserve of 384 MiB plus a sixteenth of the limit: 448 MiB of a 1 GiB container, 640 MiB of a 4 GiB one.
# A plain percentage would leave too little room in a small container, where the kernel then kills the process before
# the heap is full, and waste it in a large one. With under about 1.75 GiB or fewer than two CPUs the JVM picks the
# Serial collector, which keeps the heap it has grown into, so the whole maximum heap must be assumed resident. The heap
# never goes below the JVM's own default of a quarter of the limit. With no limit the kernel has nothing to enforce,
# and the JVM keeps its default.
#
# An operator's initial heap (-Xms, InitialHeapSize) leaves the maximum to the JVM as well: the JVM refuses to start
# with an initial heap above an explicit maximum, but raises its own default maximum to meet it.
#
# An OutOfMemoryError ends the process rather than leaving it running with threads that died mid-task; the
# orchestrator restarts it. A heap dump on OutOfMemoryError is not an exit policy, so it keeps the exit default.
HEAP_RESERVE_FIXED_MIB=384
HEAP_RESERVE_LIMIT_DIVISOR=16
# The container runtime mounts the container's own cgroup here, under cgroup v2 and v1 alike; tests point it at a
# fake hierarchy.
CGROUP_ROOT=${ENTRYPOINT_CGROUP_ROOT:-/sys/fs/cgroup}

# Prints the container's memory limit in bytes, or fails when there is none: "max" under cgroup v2, a value too large
# to be a real limit (cgroup v1 reports none as a value near 2^63), or no readable file.
container_memory_limit() {
  local file value
  for file in "$CGROUP_ROOT/memory.max" "$CGROUP_ROOT/memory/memory.limit_in_bytes"; do
    [ -r "$file" ] || continue
    read -r value < "$file" || true
    case "$value" in
      ''|*[!0-9]*) return 1 ;;
    esac
    # At most 18 digits is under 2^60 bytes, and safe in the shell's 64-bit arithmetic.
    [ "${#value}" -le 18 ] || return 1
    echo "$((10#$value))"
    return 0
  done
  return 1
}

OPERATOR_JVM_OPTS="${JAVA_OPTS} ${JAVA_TOOL_OPTIONS:-} ${JDK_JAVA_OPTIONS:-}"
HEAP_OPTS=""
case "$OPERATOR_JVM_OPTS" in
  *-Xmx*|*MaxHeapSize*|*MaxRAMPercentage*|*MaxRAM=*|*-Xms*|*InitialHeapSize*)
    echo "docker-entrypoint: heap size set by the JVM options; no default added" >&2 ;;
  *)
    if LIMIT_BYTES=$(container_memory_limit); then
      LIMIT_MIB=$((LIMIT_BYTES / 1048576))
      RESERVE_MIB=$((HEAP_RESERVE_FIXED_MIB + LIMIT_MIB / HEAP_RESERVE_LIMIT_DIVISOR))
      HEAP_MIB=$((LIMIT_MIB - RESERVE_MIB))
      if [ "$HEAP_MIB" -lt $((LIMIT_MIB / 4)) ]; then
        HEAP_MIB=$((LIMIT_MIB / 4))
        echo "docker-entrypoint: maximum heap ${HEAP_MIB} MiB (a quarter of the container memory limit of ${LIMIT_MIB} MiB," \
          "too small to keep a ${RESERVE_MIB} MiB reserve)" >&2
      else
        echo "docker-entrypoint: maximum heap ${HEAP_MIB} MiB (container memory limit ${LIMIT_MIB} MiB less a" \
          "${RESERVE_MIB} MiB reserve)" >&2
      fi
      HEAP_OPTS="-Xmx${HEAP_MIB}m"
    else
      echo "docker-entrypoint: no container memory limit under ${CGROUP_ROOT}; the JVM sizes the heap at its own default" >&2
    fi ;;
esac
case "$OPERATOR_JVM_OPTS" in
  *ExitOnOutOfMemoryError*|*CrashOnOutOfMemoryError*|*-XX:OnOutOfMemoryError*) ;;
  *) HEAP_OPTS="${HEAP_OPTS} -XX:+ExitOnOutOfMemoryError" ;;
esac

# Execute the Java application with the provided options, passing through any container CMD arguments. JAVA_OPTS
# comes last, so an operator's setting wins over a default even where the checks above did not recognise it.
exec java $HEAP_OPTS $DEBUG_OPTS $JAVA_OPTS -jar app.jar "$@"
