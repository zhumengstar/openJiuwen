package com.openjiuwen.swarm.plugin.cordis.core;

/**
 * TS {@code symbols} object — {@code Symbol.for('cordis.X')} keys. Java has
 * no symbols, so these are {@code String} constants (SKILL §4.1). Internal
 * slots referenced by name.
 */
public final class Symbols {

    public static final String SHADOW = "cordis.shadow";
    public static final String CALLER = "cordis.caller";
    public static final String RECEIVER = "cordis.receiver";
    public static final String ORIGINAL = "cordis.original";
    public static final String METADATA = "cordis.metadata";
    public static final String INIT_HOOKS = "cordis.initHooks";
    public static final String CHECK_PROTO = "cordis.checkProto";
    public static final String EFFECT = "cordis.effect";
    public static final String FILTER = "cordis.filter";
    public static final String ISOLATE = "cordis.isolate";
    public static final String INTERCEPT = "cordis.intercept";
    public static final String INIT = "cordis.init";
    public static final String CHECK = "cordis.check";
    public static final String CONFIG = "cordis.config";
    public static final String INVOKE = "cordis.invoke";
    public static final String EXTEND = "cordis.extend";
    public static final String TRACKER = "cordis.tracker";
    public static final String RESOLVE_CONFIG = "cordis.resolveConfig";
    public static final String IS = "cordis.is";
    /**
     * TS {@code Symbol.for('cordis.entry')} — the entry attached to a context.
     */
    public static final String ENTRY = "cordis.entry";
    /**
     * TS {@code Symbol.for('cordis.group')} — marks a plugin as a Group.
     */
    public static final String ENTRY_GROUP_KEY = "cordis.group";
    /**
     * Sentinel epoch meaning "no active runtime" — TS {@code INACTIVE}.
     */
    public static final String INACTIVE = "__INACTIVE__";

    private Symbols() {
    }
}
