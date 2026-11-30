# Model configuration selection

Authenticated Consumer users can maintain private model configurations through
the following workspace-scoped endpoints:

- `GET /agentic/model-configs`
- `POST /agentic/model-configs`
- `GET /agentic/model-configs/{model_config_id}`
- `PATCH /agentic/model-configs/{model_config_id}`
- `DELETE /agentic/model-configs/{model_config_id}`

The server assigns both `owner_user_id` and the stable `user:<id>` identifier.
Clients cannot change either value. List and detail responses never contain an
API key; `has_api_key` only indicates whether one is stored.

Knowledge-question run creation accepts an optional `model_config_id`:

```json
{
  "request": "Answer the question using the knowledge package",
  "session_id": "knowledge-chat-demo",
  "model_config_id": "user:user_model_example"
}
```

`model_config_id` must be a string or `null`; object, array, numeric, and
boolean values are rejected as `INVALID_MODEL_CONFIG` (`422`).

The knowledge-question endpoints `POST /agentic/runs` and
`POST /agentic/runs/sync` retain the existing `model_profile_id` field as a
compatibility alias. If neither field is sent, the effective default model is
resolved when the run is admitted. The bundled evaluation/benchmark runners
do not send `model_config_id`; private model selection is intended for
knowledge-question runs only.

An explicit identifier must exist, be enabled, and be visible to the caller.
The API does not fall back to the default model when explicit selection fails:

- missing configuration: `MODEL_CONFIG_NOT_FOUND` (`404`);
- private configuration owned by another user: `MODEL_CONFIG_FORBIDDEN` (`403`);
- disabled or incomplete configuration: `MODEL_CONFIG_UNAVAILABLE` (`409`).

Global and workspace model profiles remain available under their existing
`global:<id>` and `workspace:<id>` identifiers. Private user profiles use the
`user:<id>` scope and are visible only to their owner.
