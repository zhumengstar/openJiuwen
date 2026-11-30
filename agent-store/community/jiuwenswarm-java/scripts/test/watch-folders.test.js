"use strict";

const assert = require("node:assert/strict");
const test = require("node:test");
const { createDebouncedGenerator } = require("../bridge/watch-folders");

test("coalesces a burst of filesystem events", async () => {
  let calls = 0;
  const schedule = createDebouncedGenerator(() => { calls += 1; }, 20);
  schedule();
  schedule();
  schedule();
  await new Promise((resolve) => setTimeout(resolve, 60));
  schedule.close();
  assert.equal(calls, 1);
});

test("does not run after close", async () => {
  let calls = 0;
  const schedule = createDebouncedGenerator(() => { calls += 1; }, 10);
  schedule();
  schedule.close();
  await new Promise((resolve) => setTimeout(resolve, 30));
  assert.equal(calls, 0);
});
