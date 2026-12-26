# Testing StreamCore

Outside testers tell the project whether a new user can get from `git clone` to seeing their topics and consumer lag, and where they get stuck. The target is under 15 minutes ([PRD](../product/PRD.md#success-measures)). Only real reports can show whether it is met.

StreamCore is experimental. Read the [known limitations](../known-limitations.md) before you start.

## How to take part

1. Note your operating system, CPU, RAM and Docker version.
2. Note the time, then run `git clone` and follow [the quickstart](../quickstart.md).
3. Note the time when you see the topics and the consumer lag. If you give up, note how long you tried and where you stopped.
4. File a [quickstart report](https://github.com/SukhmanAulakh18/StreamCore/issues/new?template=quickstart_report.yml). Found a bug on the way? File a [bug report](https://github.com/SukhmanAulakh18/StreamCore/issues/new?template=bug_report.yml) as well.

## How long it takes

The time is the thing being measured, so no figure is given here as a promise. The goal is under 15 minutes to topics and lag; filling in the report comes on top.

## What is shared

Only what you write in the issue. StreamCore has no telemetry and sends nothing home. The issue is public, and your report and time are published in [the results](results.md) with a link to it. Do not paste credentials or event payloads.
