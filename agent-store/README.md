# Agent Store

A curated collection of AI agent implementations, including examples and templates for building intelligent agents.

## Overview

Agent Store is an open-source repository that provides a diverse collection of AI agent implementations. Whether you are looking for examples, templates, or a starting point for building your own agents, this repository offers a variety of agents across different domains and use cases.

## 📁 Project Structure

```
agent-store/
├── community/          # Active agent implementations
│   ├── deepcode/      # Code analysis and research agent
│   ├── finsight-agent/ # Financial insights agent
│   └── vibe-agent/    # Vibe-based agent
├── archived/          # Inactive agents (kept for reference)
├── templates/         # Agent templates and metadata schemas
│   ├── coded-agents/  # Code-based agent templates
│   └── no-code-agents/# No-code agent templates
├── AGENT_GUIDELINES.md # Guidelines for creating agents
├── CONTRIBUTING.md    # Contribution guidelines
└── README.md          # This file
```

### Community vs Archived

- **`community/`**: Contains actively maintained agents that are functional and up to date
- **`archived/`**: Contains agents that are no longer actively maintained but kept for reference

## 🚀 Quick Start

### Explore Agents

1. **Browse available agents**: Check the available agents in the `community/` folder
2. **Read the agent documentation**: Each agent includes a `README.md` with setup and usage instructions
3. **Check the metadata**: View `metadata.json` for agent information, tags, and categories

### Use an Agent

1. **Navigate to the agent directory**:
   ```bash
   cd community/your-agent-name
   ```

2. **Read the README**: Follow the agent-specific setup instructions
   ```bash
   cat README.md
   ```

3. **Install dependencies**: Follow the agent's installation guide
   ```bash
   # Example for a Python agent
   pip install -r requirements.txt
   ```

4. **Configure**: Set up environment variables and configuration
   ```bash
   # Copy the example configuration
   cp .env.example .env
   # Edit .env with your API keys
   ```

5. **Run the agent**: Follow the usage instructions in the README

## 📋 Available Agents

### Active Agents (community/)

| Agent | Description | Category | Tags |
|-------|-------------|----------|------|
| [deepcode](community/deepcode/) | Code analysis and research agent with multi-agent capabilities | Code | code, research, analysis |
| [finsight-agent](community/finsight-agent/) | Financial insights and analysis agent | Finance | finance, analysis, trading |
| [vibe-agent](community/vibe-agent/) | Vibe-based agent implementation | General | automation, workflow |

*Note: See each agent's `metadata.json` for complete information*

## 🛠️ Requirements

Requirements vary by agent. Common requirements include:

- **Python 3.8+** (for Python-based agents)
- **Node.js** (for JavaScript/TypeScript agents)
- **API keys** (vary by agent - see individual READMEs)
- **Dependencies** (see each agent's `requirements.txt` or `package.json`)

## 📖 Documentation

- **[Agent Guidelines](AGENT_GUIDELINES.md)**: Comprehensive guide for creating and submitting agents
- **[Contributing Guide](CONTRIBUTING.md)**: How to contribute to this project
- **Agent READMEs**: Each agent contains detailed documentation in its directory

## 🤝 Contributing

We welcome contributions! Whether you want to:

- Add a new agent
- Improve an existing agent
- Fix bugs
- Enhance documentation

Please read our [Contributing Guide](CONTRIBUTING.md) and [Agent Guidelines](AGENT_GUIDELINES.md) to get started.

### Quick Contribution Steps

1. Fork the repository
2. Create a branch for your contribution
3. Follow the [Agent Guidelines](AGENT_GUIDELINES.md)
4. Submit a pull request

## 📝 Agent Requirements

All agents in the `community/` folder must:

1. ✅ Include a valid `metadata.json` file (see examples in `templates/`)
2. ✅ Include comprehensive `README.md` documentation
3. ✅ **Never include API keys, tokens, or sensitive information**
4. ✅ Provide example configuration files (`.env.example`, etc.)
5. ✅ Follow security best practices
6. ✅ Be licensed under Apache 2.0 (or an approved alternative)

See the [Agent Guidelines](AGENT_GUIDELINES.md) for full requirements.

## 🔒 Security

**Important**: This repository does not accept:

- ❌ API keys or access tokens
- ❌ Private credentials or passwords
- ❌ Secret keys or authentication tokens
- ❌ Any other sensitive information

All agents must use environment variables or configuration files (with examples provided) to handle sensitive data. For details, see [Agent Guidelines - Security Requirements](AGENT_GUIDELINES.md#security-requirements).

## 📄 License

This project is licensed under the Apache License 2.0 - see the [LICENSE](LICENSE) file for details.

Individual agents may specify their own licenses, but they must be compatible with the project license.

## 🙏 Acknowledgements

Thanks to all contributors who share their agent implementations with the community!

## 📧 Contact

- **Issues**: [GitHub Issues](https://github.com/openJiuwen-ai/agent-store/issues)
- **Security**: For security issues, contact the maintainers directly

## 🌟 Star History

If you find this project useful, please consider giving it a star! ⭐

---

**Happy agent building!** 🚀

This product serves solely as a workflow orchestration tool and does not embed any AI model capabilities. When users integrate AI models for specific business scenarios, they shall bear full responsibility for compliance obligations under the EU AI Act and other relevant regulatory frameworks.

