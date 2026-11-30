/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2025. All rights reserved.
 */

package com.openjiuwen.swarm.common.schema;

import java.util.HashMap;
import java.util.Map;

/**
 * Gateway RPC method-name enumeration.
 *
 * <p>Mirrors Python's {@code jiuwenswarm.common.schema.message.ReqMethod} enum. Each constant's
 * string value is the wire method name (e.g. {@code "chat.send"}).
 *
 * @since 0.2.0
 */
public enum ReqMethod {
    INITIALIZE("initialize"),
    ACP_TOOL_RESPONSE("acp.tool_response"),

    CHAT_SEND("chat.send"),
    CHAT_RESUME("chat.resume"),
    CHAT_CANCEL("chat.interrupt"),
    CHAT_ANSWER("chat.user_answer"),
    CHAT_SWARMFLOW_REPLY("chat.swarmflow_reply"),
    SSH_RELAY("ssh.relay"),
    HISTORY_GET("history.get"),
    COMMAND_BTW("command.btw"),
    COMMAND_ADD_DIR("command.add_dir"),
    COMMAND_CHROME("command.chrome"),
    COMMAND_COMPACT("command.compact"),
    COMMAND_COMPACT_PARTIAL("command.compact_partial"),
    COMMAND_CONTEXT("command.context"),
    COMMAND_RECAP("command.recap"),
    COMMAND_DIFF("command.diff"),
    COMMAND_SIMPLIFY("command.simplify"),
    COMMAND_MCP("command.mcp"),
    COMMAND_MODEL("command.model"),
    COMMAND_RESUME("command.resume"),
    COMMAND_SANDBOX("command.sandbox"),
    COMMAND_SESSION("command.session"),
    COMMAND_WORKFLOWS("command.workflows"),
    COMMAND_STATUS("command.status"),
    COMMAND_GOAL("command.goal"),

    CONFIG_GET("config.get"),
    CONFIG_SET("config.set"),
    CHANNEL_GET("channel.get"),

    SESSION_LIST("session.list"),
    SESSION_CREATE("session.create"),
    SESSION_SWITCH("session.switch"),
    SESSION_DELETE("session.delete"),
    SESSION_RENAME("session.rename"),
    SESSION_FORK("session.fork"),
    SESSION_REBIND_PROJECT("session.rebind_project"),
    SESSION_REWIND("session.rewind"),
    SESSION_REWIND_AND_RESTORE("session.rewind_and_restore"),
    SESSION_REWIND_CONTEXT("session.rewind_context"),
    SESSION_REWIND_COMPACT("session.rewind_compact"),
    SESSION_RESTORE_FILES("session.restore_files"),
    HISTORY_LIST_TURNS("history.list_turns"),
    TEAM_TEMPLATES_LIST("team.templates.list"),
    TEAM_BINDINGS_LIST("team.bindings.list"),
    TEAM_BINDING_CREATE("team.binding.create"),
    TEAM_BINDING_GENERATE("team.binding.generate"),
    TEAM_SESSION_BIND("team.session.bind"),
    TEAM_DELETE("team.delete"),

    PATH_GET("path.get"),
    PATH_SET("path.set"),

    BROWSER_RUNTIME_RESTART("browser.runtime_restart"),

    CONFIG_CACHE_CLEAR("config.cache_clear"),
    AGENT_RELOAD_CONFIG("agent.reload_config"),
    AGENT_PREWARM_SYNC("agent.prewarm.sync"),

    MEMORY_COMPUTE("memory.compute"),

    PROACTIVE_TICK("proactive.tick"),

    FILES_LIST("files.list"),
    FILES_GET("files.get"),
    TTS_SYNTHESIZE("tts.synthesize"),

    AGENTS_LIST("agents.list"),
    AGENTS_GET("agents.get"),
    AGENTS_CREATE("agents.create"),
    AGENTS_UPDATE("agents.update"),
    AGENTS_DELETE("agents.delete"),
    AGENTS_ENABLE("agents.enable"),
    AGENTS_DISABLE("agents.disable"),
    AGENTS_TOOLS_LIST("agents.tools_list"),
    AGENT_SWITCH("3rdagent.switch"),
    AGENT_LIST("3rdagent.list"),

    SKILLS_MARKETPLACE_LIST("skills.marketplace.list"),
    SKILLS_LIST("skills.list"),
    SKILLS_INSTALLED("skills.installed"),
    SKILLS_GET("skills.get"),
    SKILLS_TOGGLE("skills.toggle"),
    SKILLS_VISIBILITY_GET("skills.visibility.get"),
    SKILLS_VISIBILITY_SET("skills.visibility.set"),
    SKILLS_VISIBILITY_UPDATE("skills.visibility.update"),
    SKILLS_INSTALL("skills.install"),
    SKILLS_IMPORT_LOCAL("skills.import_local"),
    SKILLS_MARKETPLACE_ADD("skills.marketplace.add"),
    SKILLS_MARKETPLACE_REMOVE("skills.marketplace.remove"),
    SKILLS_MARKETPLACE_TOGGLE("skills.marketplace.toggle"),
    SKILLS_UNINSTALL("skills.uninstall"),
    SKILLS_ONLINE_SEARCH("skills.online_search.search"),
    SKILLS_SKILLNET_SEARCH("skills.skillnet.search"),
    SKILLS_SKILLNET_INSTALL("skills.skillnet.install"),
    SKILLS_SKILLNET_INSTALL_STATUS("skills.skillnet.install_status"),
    SKILLS_SKILLNET_EVALUATE("skills.skillnet.evaluate"),
    SKILLS_CLAWHUB_GET_TOKEN("skills.clawhub.get_token"),
    SKILLS_CLAWHUB_SET_TOKEN("skills.clawhub.set_token"),
    SKILLS_CLAWHUB_SEARCH("skills.clawhub.search"),
    SKILLS_CLAWHUB_DOWNLOAD("skills.clawhub.download"),
    SKILLS_TEAMSKILLS_HUB_INFO("skills.teamskillshub.info"),
    SKILLS_TEAMSKILLS_HUB_INIT("skills.teamskillshub.init"),
    SKILLS_TEAMSKILLS_HUB_VALIDATE("skills.teamskillshub.validate"),
    SKILLS_TEAMSKILLS_HUB_PACK("skills.teamskillshub.pack"),
    SKILLS_TEAMSKILLS_HUB_SEARCH("skills.teamskillshub.search"),
    SKILLS_TEAMSKILLS_HUB_INSTALL("skills.teamskillshub.install"),
    SKILLS_TEAMSKILLS_HUB_PUBLISH("skills.teamskillshub.publish"),
    SKILLS_TEAMSKILLS_HUB_DELETE("skills.teamskillshub.delete"),
    SKILLS_RETRIEVAL_STATUS("skills.retrieval.status"),
    SKILLS_RETRIEVAL_INDEX_BUILD("skills.retrieval.index_build"),
    SKILLS_RETRIEVAL_INDEX_CANCEL("skills.retrieval.index_cancel"),
    SKILLS_RETRIEVAL_SEARCH("skills.retrieval.search"),
    SKILLS_RETRIEVAL_TREE("skills.retrieval.tree"),
    SKILLS_EVOLUTION_STATUS("skills.evolution.status"),
    SKILLS_EVOLUTION_GET("skills.evolution.get"),
    SKILLS_EVOLUTION_SAVE("skills.evolution.save"),

    SKILLS_GRAPH_BUILD("skills.graph.build"),
    SKILLS_GRAPH_STATUS("skills.graph.status"),
    SKILLS_GRAPH_GET("skills.graph.get"),
    SKILLS_GRAPH_CANCEL("skills.graph.cancel"),

    PLUGINS_LIST("plugins.list"),
    PLUGINS_INSTALL("plugins.install"),
    PLUGINS_UNINSTALL("plugins.uninstall"),
    PLUGINS_ENABLE("plugins.enable"),
    PLUGINS_DISABLE("plugins.disable"),
    PLUGINS_RELOAD("plugins.reload"),

    EXTENSIONS_LIST("extensions.list"),
    EXTENSIONS_IMPORT("extensions.import"),
    EXTENSIONS_DELETE("extensions.delete"),
    EXTENSIONS_TOGGLE("extensions.toggle"),

    HOOKS_LIST("hooks.list"),

    HEARTBEAT_GET_CONF("heartbeat.get_conf"),
    HEARTBEAT_SET_CONF("heartbeat.set_conf"),

    PERMISSIONS_TOOLS_GET("permissions.tools.get"),
    PERMISSIONS_TOOLS_SET("permissions.tools.set"),
    PERMISSIONS_TOOLS_UPDATE("permissions.tools.update"),
    PERMISSIONS_TOOLS_DELETE("permissions.tools.delete"),
    PERMISSIONS_RULES_GET("permissions.rules.get"),
    PERMISSIONS_RULES_CREATE("permissions.rules.create"),
    PERMISSIONS_RULES_UPDATE("permissions.rules.update"),
    PERMISSIONS_RULES_DELETE("permissions.rules.delete"),
    PERMISSIONS_APPROVAL_OVERRIDES_GET("permissions.approval_overrides.get"),
    PERMISSIONS_APPROVAL_OVERRIDES_DELETE("permissions.approval_overrides.delete"),

    CHANNEL_FEISHU_GET_CONF("channel.feishu.get_conf"),
    CHANNEL_FEISHU_SET_CONF("channel.feishu.set_conf"),

    CHANNEL_XIAOYI_GET_CONF("channel.xiaoyi.get_conf"),
    CHANNEL_XIAOYI_SET_CONF("channel.xiaoyi.set_conf"),

    CHANNEL_TELEGRAM_GET_CONF("channel.telegram.get_conf"),
    CHANNEL_TELEGRAM_SET_CONF("channel.telegram.set_conf"),
    CHANNEL_SLACK_GET_CONF("channel.slack.get_conf"),
    CHANNEL_SLACK_SET_CONF("channel.slack.set_conf"),
    CHANNEL_DINGTALK_GET_CONF("channel.dingtalk.get_conf"),
    CHANNEL_DINGTALK_SET_CONF("channel.dingtalk.set_conf"),

    CHANNEL_WHATSAPP_GET_CONF("channel.whatsapp.get_conf"),
    CHANNEL_WHATSAPP_SET_CONF("channel.whatsapp.set_conf"),
    CHANNEL_WECHAT_GET_CONF("channel.wechat.get_conf"),
    CHANNEL_WECHAT_SET_CONF("channel.wechat.set_conf"),
    CHANNEL_WECHAT_GET_LOGIN_UI("channel.wechat.get_login_ui"),
    CHANNEL_WECHAT_UNBIND("channel.wechat.unbind"),

    UPDATER_GET_STATUS("updater.get_status"),
    UPDATER_CHECK("updater.check"),
    UPDATER_DOWNLOAD("updater.download"),
    UPDATER_GET_CONF("updater.get_conf"),
    UPDATER_SET_CONF("updater.set_conf"),

    TEAM_SNAPSHOT("team.snapshot"),
    TEAM_HISTORY_GET("team.history.get"),
    TEAM_MEMBERS_GET("team.members.get"),
    TEAM_MQ_PUBLISH("team.mq.publish"),
    TEAM_EXTERNAL_EVENT("team.external_event"),
    TEAM_HUMAN_MESSAGE("team.human.message"),

    HARNESS_PACKAGES_GET("harness.packages.get"),
    HARNESS_PACKAGES_SCAN("harness.packages.scan"),
    HARNESS_PACKAGES_ACTIVATE("harness.packages.activate"),
    HARNESS_PACKAGES_DEACTIVATE("harness.packages.deactivate"),
    HARNESS_PACKAGES_DELETE("harness.packages.delete"),
    HARNESS_PACKAGES_IMPORT("harness.packages.import"),
    HARNESS_PACKAGES_EXPORT("harness.packages.export"),

    SCHEDULE_CHECK_CONFIG("schedule.check_config"),
    SCHEDULE_UPDATE_CONFIG("schedule.update_config"),
    SCHEDULE_CREATE("schedule.create"),
    SCHEDULE_RUN("schedule.run"),
    SCHEDULE_LIST("schedule.list"),
    SCHEDULE_STATUS("schedule.status"),
    SCHEDULE_LOGS("schedule.logs"),
    SCHEDULE_CANCEL("schedule.cancel"),
    SCHEDULE_DELETE("schedule.delete"),
    ISSUE_WATCH_ONCE("issue.watch_once"),
    ISSUE_STATE_LIST("issue.state.list"),
    ISSUE_DELETE("issue.delete"),
    ISSUE_MATRIX("issue.matrix");

    private final String value;

    ReqMethod(String value) {
        this.value = value;
    }

    /**
     * Wire string value (e.g. {@code "chat.send"}).
     *
     * @return the wire method name
     * @since 0.2.0
     */
    public String value() {
        return value;
    }

    /** Lookup cache, populated lazily on first access. */
    private static final Map<String, ReqMethod> VALUE_INDEX = new HashMap<>();
    static {
        for (ReqMethod m : values()) {
            VALUE_INDEX.put(m.value, m);
        }
    }

    /**
     * Resolve a raw wire method string to a {@link ReqMethod}.
     *
     * @param raw raw wire string (case-sensitive; only {@code chat.send} matches {@code CHAT_SEND})
     * @return the matching constant, or {@code null} if not found
     * @since 0.2.0
     */
    public static ReqMethod fromRaw(String raw) {
        if (raw == null) {
            return null;
        }
        return VALUE_INDEX.get(raw);
    }
}
