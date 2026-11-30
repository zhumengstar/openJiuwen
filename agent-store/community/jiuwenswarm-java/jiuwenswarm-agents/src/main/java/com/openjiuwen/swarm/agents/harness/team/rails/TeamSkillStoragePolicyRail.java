/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026. All rights reserved.
 */

package com.openjiuwen.swarm.agents.harness.team.rails;

import com.openjiuwen.core.singleagent.rail.AgentCallbackContext;
import com.openjiuwen.harness.rails.DeepAgentRail;
import com.openjiuwen.swarm.agents.harness.team.TeamPromptMessageSupport;


/**
 * Inject team skill storage policy into member prompts.
 *
 * <p>The policy text is identical for every member of a team and stays in the
 * system prompt, so the whole team shares one cacheable prompt prefix. It names
 * only team-level paths; the member's own workspace is per-member and is
 * delivered by the team rail as part of the member's identity, together with
 * the rule that new skills must not be created there.
 *
 * <p>Translation of {@code jiuwenswarm/agents/harness/team/rails/team_skill_storage_policy_rail.py}.
 *
 * <p>The named section is inserted into the current model request rather than
 * an agent-global prompt builder, preserving concurrent member isolation.
 */
public class TeamSkillStoragePolicyRail extends DeepAgentRail {

    /** The filename for the skill visibility declaration document. */
    public static final String SKILL_VISIBILITY_FILENAME = "skills-visibility.json";

    public static final String SECTION_NAME = "team_skill_storage_policy";
    public static final int SECTION_PRIORITY = 39;

    private final String globalSkillsDir;
    private final String teamWorkspaceRoot;
    private final String teamSkillVisibilityFile;

    /**
     * Bind the rail to the team-level paths named by the policy.
     *
     * @param globalSkillsDir         the one physical Skill library every agent reads
     * @param teamWorkspaceRoot       team shared workspace root (holds no Skill sources)
     * @param teamSkillVisibilityFile team {@code skills-visibility.json} path (visibility only)
     */
    public TeamSkillStoragePolicyRail(
            String globalSkillsDir,
            String teamWorkspaceRoot,
            String teamSkillVisibilityFile) {
        this.globalSkillsDir = globalSkillsDir;
        this.teamWorkspaceRoot = teamWorkspaceRoot;
        this.teamSkillVisibilityFile = teamSkillVisibilityFile;
        setPriority(5);
    }

    @Override
    public void beforeModelCall(AgentCallbackContext ctx) {
        String language = ctx != null && ctx.getExtra() != null
                ? String.valueOf(ctx.getExtra().getOrDefault("language", "cn")) : "cn";
        TeamPromptMessageSupport.replaceSystemSection(ctx, SECTION_NAME,
                "en".equals(language) ? buildEnContent() : buildCnContent());
    }

    /**
     * Build the Chinese prompt section.
     */
    public String buildCnContent() {
        String visibilityOnlyPaths = formatVisibilityOnlyPaths("cn");
        return "# Team Skill 存储规则\n\n"
                + "在 team 模式中，凡是创建、转换、修改或优化 Skill / Swarm Skill / Team Skill，"
                + "最终 skill 源目录必须写入全局公共技能目录。\n\n"
                + "- 全局公共技能目录：`" + globalSkillsDir + "`\n"
                + "- 新 skill 的入口文件必须是：`" + globalSkillsDir + "/<skill-name>/SKILL.md`\n"
                + "- `assets/`、`scripts/`、`references/`、模板、示例、验证脚本等配套资源，"
                + "必须放在同一个 `<skill-name>/` 目录下。\n"
                + "- 成员 workspace 和 team workspace 下只有 `" + SKILL_VISIBILITY_FILENAME
                + "` 这一个可见性声明文件，绝不能在其中创建 skill 实体；它们不存放任何 skill 源文件。\n"
                + visibilityOnlyPaths
                + "- 所有 skill 实体唯一存放于上面的全局公共技能目录，也不要写到当前目录或临时目录。";
    }

    /**
     * Build the English prompt section.
     */
    public String buildEnContent() {
        String visibilityOnlyPaths = formatVisibilityOnlyPaths("en");
        return "# Team Skill Storage Policy\n\n"
                + "In team mode, whenever you create, convert, modify, or optimize a Skill, "
                + "Swarm Skill, or Team Skill, the final skill source directory must be "
                + "written under the global shared skills directory.\n\n"
                + "- Global shared skills directory: `" + globalSkillsDir + "`\n"
                + "- A new skill entry file must be: `" + globalSkillsDir + "/<skill-name>/SKILL.md`\n"
                + "- Put related `assets/`, `scripts/`, `references/`, templates, examples, "
                + "and validation scripts under the same `<skill-name>/` directory.\n"
                + "- A member workspace and the team workspace hold a single `"
                + SKILL_VISIBILITY_FILENAME + "` visibility declaration and nothing else "
                + "about skills; never create a skill entity inside them.\n"
                + visibilityOnlyPaths
                + "- Every skill entity lives in the global shared skills directory above, "
                + "and never in the current directory or a temporary directory.";
    }

    /**
     * Format the team-level paths that declare visibility but store nothing.
     */
    private String formatVisibilityOnlyPaths(String language) {
        String separator = "cn".equals(language) ? "：" : ": ";
        StringBuilder lines = new StringBuilder();
        if (teamWorkspaceRoot != null && !teamWorkspaceRoot.isBlank()) {
            String label = "cn".equals(language) ? "team 共享工作区" : "Team shared workspace";
            lines.append("- ").append(label).append(separator).append("`").append(teamWorkspaceRoot).append("`\n");
        }
        if (teamSkillVisibilityFile != null && !teamSkillVisibilityFile.isBlank()) {
            String label = "cn".equals(language)
                    ? "team skill 可见性声明文件"
                    : "Team skill visibility declaration file";
            lines.append("- ").append(label).append(separator).append("`").append(teamSkillVisibilityFile).append("`\n");
        }
        return lines.toString();
    }
}
