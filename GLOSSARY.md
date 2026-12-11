# Jenavi MCP

The tool surface through which LLM agents query Jenavi's building, indoor-space, sensor and actuator data.

## Language

**Unresolved reference**:
An identifier or name supplied to a tool that matches no entity in Jenavi, such as an unknown building ID or a misspelled device ID.
_Avoid_: not found error, invalid ID, empty result

**Empty match**:
A request whose references all resolve, but whose scope or interval contains no matching data.
_Avoid_: no results, not found

**Installed space**:
The room in which a device is physically mounted.
_Avoid_: location, device room

**Observed space**:
The room whose conditions a sensor's datastream measures; it can differ from, or be missing alongside, the installed space.
_Avoid_: measured room, target room
