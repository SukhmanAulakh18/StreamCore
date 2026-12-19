# ADR-0013: Blocking I/O with one virtual thread per connection

## Status
Accepted (2026-12-19). Implemented in Phase 2.

## Context
The engine needs a TCP server for wire protocol v1. It must bound memory and connections, enforce timeouts, and shut down gracefully.

## Options considered
1. A Java NIO selector loop with explicit buffers and state machines
2. Netty
3. Blocking sockets with one virtual thread per connection

## Decision
Use blocking sockets with one virtual thread per connection, for now. One platform thread accepts connections.

## Reasons
- It is the simplest correct code: a connection is a plain read, handle, write loop.
- Requests on one connection are handled in order without extra machinery.
- Virtual threads make thousands of mostly idle connections cheap.
- The proposal says to start simple and optimize with NIO only when measurements justify it.
- No new dependency is needed.

## Trade-offs
- A thread hop per request.
- No pipelining within one connection: one request is handled at a time.
- Per-connection memory is harder to bound than with explicit buffers. Here it is bounded by `maxFrameBytes` times `maxConnections`.

## Validation
`ServerTest` (limits, timeouts, malformed input, concurrency, graceful shutdown).

## Revisit when
Phase 6 measurements show the server, not the disk, is the bottleneck.
