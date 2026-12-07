# ResearchZosho for assistants

Research with every sentence checked against its source. This plugin gives an assistant the ResearchZosho
tools and a skill that says when to use each: a quick cited answer from the web in seconds, a check of a
draft's citations before it is given to a person, and deep research runs whose reports are kept in the
person's own library.

It starts a ResearchZosho library on your own computer through `npx @wyrdsekai/researchzosho-mcp`. The
first start downloads ResearchZosho; it needs Java 21 or newer. To use a ResearchZosho service instead,
connect your assistant to the service's `/mcp` address.

## Install

In Claude Code:

    /plugin install researchzosho --marketplace Wyrdsekai/researchzosho

Other assistants that read Agent Skills: copy the folder `skills/researchzosho` into `.agents/skills/`
(or `~/.claude/skills/`) and connect the assistant to ResearchZosho by MCP.

An assistant whose app takes skills from the MCP server it connects to gets this skill with the
connection, from a library or a service alike, and needs neither the plugin nor the folder for it.

More: https://researchzosho.org
