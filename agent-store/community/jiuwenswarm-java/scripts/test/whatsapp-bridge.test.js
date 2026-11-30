"use strict";

const assert = require("node:assert/strict");
const test = require("node:test");
const { extractText } = require("../bridge/whatsapp-bridge");

test("extracts supported WhatsApp text payloads without starting a connection", () => {
  assert.equal(extractText({ conversation: "hello" }), "hello");
  assert.equal(extractText({ extendedTextMessage: { text: "extended" } }), "extended");
  assert.equal(extractText({ imageMessage: { caption: "caption" } }), "caption");
  assert.equal(extractText({ reactionMessage: {} }), "");
  assert.equal(extractText(null), "");
});
