/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.studio.dsl.questioner;

import java.util.ArrayList;
import java.util.Collection;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * Persisted questioner state (Python {@code QuestionerState} subset).
 *
 * @since 2026-08-25
 */
public final class QuestionerState {
    /**
     * KEY.
     *
     * @since 0.1.0
     */
    public static final String KEY = "questioner_state";

    /**
     * START.
     *
     * @since 0.1.0
     */
    public static final String START = "start";

    /**
     * USER_INTERACT.
     *
     * @since 0.1.0
     */
    public static final String USER_INTERACT = "user_interact";

    /**
     * END.
     *
     * @since 0.1.0
     */
    public static final String END = "end";

    private String status = START;
    private String question = "";
    private String userResponse = "";
    private int responseNum;
    private final Map<String, Object> extractedFields = new LinkedHashMap<>();
    private final Set<String> fieldsCheckFailed = new HashSet<>();
    private boolean needUserConfirm = true;
    private boolean userBreak;
    private final Map<String, Object> inputs = new LinkedHashMap<>();
    private final Map<String, Object> reflectionMap = new LinkedHashMap<>();
    private final List<Map<String, String>> dialogue = new ArrayList<>();

    /**
     * fromMap.
     *
     * @param raw raw
     * @return result
     */

    @SuppressWarnings("unchecked")
    public static QuestionerState fromMap(Map<String, Object> raw) {
        QuestionerState s = new QuestionerState();
        if (raw == null) {
            return s;
        }
        Object st = raw.get("status");
        if (st != null) {
            s.status = String.valueOf(st);
        }
        Object q = raw.get("question");
        if (q != null) {
            s.question = String.valueOf(q);
        }
        Object rn = raw.get("response_num");
        if (rn instanceof Number n) {
            s.responseNum = n.intValue();
        }
        Object fields = raw.get("extracted_key_fields");
        if (!(fields instanceof Map<?, ?>)) {
            fields = raw.get("extracted_fields");
        }
        if (fields instanceof Map<?, ?> m) {
            m.forEach((k, v) -> s.extractedFields.put(String.valueOf(k), v));
        }
        Object failed = raw.get("fields_check_failed");
        if (failed instanceof Iterable<?> it) {
            for (Object o : it) {
                s.fieldsCheckFailed.add(String.valueOf(o));
            }
        }
        Object reflection = raw.get("reflection_map");
        if (reflection instanceof Map<?, ?> rm) {
            rm.forEach((k, v) -> s.reflectionMap.put(String.valueOf(k), v));
        }
        Object ur = raw.get("user_response");
        if (ur != null) {
            s.userResponse = String.valueOf(ur);
        }
        Object nuc = raw.get("need_user_confirm");
        s.needUserConfirm = nuc instanceof Boolean b ? b : true;
        s.userBreak = raw.get("user_break") instanceof Boolean ub && ub;
        Object ins = raw.get("inputs");
        if (ins instanceof Map<?, ?> im) {
            im.forEach((k, v) -> s.inputs.put(String.valueOf(k), v));
        }
        readDialogue(s, raw.get("dialogue"));
        return s;
    }

    private static void readDialogue(QuestionerState state, Object dialogueRaw) {
        if (!(dialogueRaw instanceof List<?> turns)) {
            return;
        }
        for (Object item : turns) {
            if (item instanceof Map<?, ?> turn) {
                Object role = turn.get("role");
                Object content = turn.get("content");
                state.appendDialogue(
                        role == null ? "user" : String.valueOf(role),
                        content == null ? "" : String.valueOf(content));
            }
        }
    }

    /**
     * toMap.
     *
     * @return result
     */
    public Map<String, Object> toMap() {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("status", status);
        m.put("question", question);
        m.put("response_num", responseNum);
        m.put("extracted_key_fields", new LinkedHashMap<>(extractedFields));
        m.put("user_response", userResponse == null ? "" : userResponse);
        m.put("fields_check_failed", Set.copyOf(fieldsCheckFailed));
        m.put("need_user_confirm", needUserConfirm);
        m.put("user_break", userBreak);
        m.put("inputs", new LinkedHashMap<>(inputs));
        m.put("reflection_map", new LinkedHashMap<>(reflectionMap));
        List<Map<String, String>> turns = new ArrayList<>();
        for (Map<String, String> turn : dialogue) {
            turns.add(new LinkedHashMap<>(turn));
        }
        m.put("dialogue", turns);
        return m;
    }

    /**
     * Turns remembered for extraction when {@code withChatHistory} is on.
     *
     * @return dialogue turns, oldest first
     */
    public List<Map<String, String>> dialogue() {
        return dialogue;
    }

    /**
     * Append one turn, skipping a consecutive duplicate.
     *
     * @param role role
     * @param content content
     */
    public void appendDialogue(String role, String content) {
        if (role == null || role.isBlank() || content == null || content.isBlank()) {
            return;
        }
        if (!dialogue.isEmpty()) {
            Map<String, String> last = dialogue.get(dialogue.size() - 1);
            if (role.equals(last.get("role")) && content.equals(last.get("content"))) {
                return;
            }
        }
        Map<String, String> turn = new LinkedHashMap<>();
        turn.put("role", role);
        turn.put("content", content);
        dialogue.add(turn);
    }

    /**
     * isUndergoingInteraction.
     *
     * @return undergoing interaction
     */
    public boolean isUndergoingInteraction() {
        return USER_INTERACT.equals(status);
    }

    /**
     * status.
     *
     * @return status
     */
    public String status() {
        return status;
    }

    /**
     * setStatus.
     *
     * @param status status
     */
    public void setStatus(String status) {
        this.status = status;
    }

    /**
     * question.
     *
     * @return question
     */
    public String question() {
        return question;
    }

    /**
     * setQuestion.
     *
     * @param question question
     */
    public void setQuestion(String question) {
        this.question = question == null ? "" : question;
    }

    /**
     * responseNum.
     *
     * @return responseNum
     */
    public int responseNum() {
        return responseNum;
    }

    /**
     * incrementResponseNum.
     *
     * @since 0.1.0
     */
    public void incrementResponseNum() {
        responseNum++;
    }

    /**
     * extractedFields.
     *
     * @return extractedFields
     */
    public Map<String, Object> extractedFields() {
        return extractedFields;
    }

    /**
     * fieldsCheckFailed.
     *
     * @return fieldsCheckFailed
     */
    public Set<String> fieldsCheckFailed() {
        return fieldsCheckFailed;
    }

    /**
     * needUserConfirm.
     *
     * @return needUserConfirm
     */
    public boolean needUserConfirm() {
        return needUserConfirm;
    }

    /**
     * setNeedUserConfirm.
     *
     * @param needUserConfirm needUserConfirm
     */
    public void setNeedUserConfirm(boolean needUserConfirm) {
        this.needUserConfirm = needUserConfirm;
    }

    /**
     * userBreak.
     *
     * @return userBreak
     */
    public boolean userBreak() {
        return userBreak;
    }

    /**
     * setUserBreak.
     *
     * @param userBreak userBreak
     */
    public void setUserBreak(boolean userBreak) {
        this.userBreak = userBreak;
    }

    /**
     * userResponse.
     *
     * @return userResponse (Python {@code user_response})
     */
    public String userResponse() {
        return userResponse;
    }

    /**
     * setUserResponse.
     *
     * @param userResponse userResponse
     */
    public void setUserResponse(String userResponse) {
        this.userResponse = userResponse == null ? "" : userResponse;
    }

    /**
     * reflectionMap.
     *
     * @return reflectionMap (Python {@code reflection_map})
     */
    public Map<String, Object> reflectionMap() {
        return reflectionMap;
    }

    /**
     * inputs.
     *
     * @return inputs snapshot
     */
    public Map<String, Object> inputs() {
        return inputs;
    }

    /**
     * Python truthiness for extracted field values ({@code if v:} in
     * questioner.py {@code _update_state_of_key_fields} / {@code _update_param_default_value}) —
     * fields reach those gates already coerced by TypeCoercer, so zero numbers, {@code False}
     * and empty containers are falsy exactly like in Python (PR#756 review). The
     * literal-"null" string stays a falsy sentinel on top: Studio data may carry a Python
     * {@code None} as the string "null".
     *
     * @param v value
     * @return true when the value may be written into extracted state
     */
    static boolean truthyValue(Object v) {
        if (v == null) {
            return false;
        }
        if (v instanceof String s) {
            return !s.isEmpty() && !"null".equalsIgnoreCase(s);
        }
        if (v instanceof Boolean b) {
            return b;
        }
        if (v instanceof Number n) {
            // Python: 0 / 0.0 falsy; bool(float('nan')) is True
            return n.doubleValue() != 0.0;
        }
        if (v instanceof Collection<?> c) {
            return !c.isEmpty();
        }
        if (v instanceof Map<?, ?> m) {
            return !m.isEmpty();
        }
        return true;
    }

    /**
     * setInputs.
     *
     * @param raw raw inputs
     */
    public void setInputs(Map<String, Object> raw) {
        inputs.clear();
        if (raw != null) {
            inputs.putAll(raw);
        }
    }
}
