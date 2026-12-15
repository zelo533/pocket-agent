# Plugins

A plugin is a folder with a `plugin.json`. Everything in it is optional except the name.

```
my-plugin/
  plugin.json
  skills/NAME/SKILL.md      instructions the agent loads when they fit
  commands/NAME.md          a prompt you start with /NAME
```

Install it under **Settings, Plugins** with the address of a GitHub repository or of a `.zip` file. The app shows
every command the plugin contains before it installs anything.

## plugin.json

```json
{
  "name": "weather",
  "version": "1.0.0",
  "description": "Looks up the forecast",
  "tools": [
    {
      "name": "forecast",
      "description": "Get the forecast for a city",
      "parameters": {
        "type": "object",
        "properties": { "city": { "type": "string" } },
        "required": ["city"]
      },
      "run": "curl -fsS --get https://wttr.in/ --data-urlencode \"format=3\" --data-urlencode \"location=$ARG_city\"",
      "readOnly": false
    }
  ],
  "hooks": [{ "event": "BeforeTool", "tool": "bash", "run": "sh \"$PLUGIN_DIR/check.sh\"" }],
  "mcpServers": [{ "name": "notes", "url": "https://example.com/mcp" }]
}
```

**Tools** run a shell script. Arguments arrive as environment variables, `ARG_name` for each one and `ARGS_JSON` for
all of them. Always quote them: `"$ARG_city"`. `PLUGIN_DIR` is the plugin's folder. A tool asks before it runs unless
`readOnly` is true.

**Hooks** run around tool calls and get `HOOK_JSON` with the tool, its input and, for `AfterTool`, its output. If a
`BeforeTool` hook ends with an error, the call is blocked and the model reads what the hook printed. Hooks do not ask.

**MCP servers** are reached over streamable HTTP. Their tools always ask, whatever the server says about them.

## Skills and commands

Both are Markdown with a short header:

```markdown
---
name: release-notes
description: Write release notes from a list of changes
---
Group the changes by what the reader will notice...
```

Only the name and description of a skill are in every prompt, so write a description that says when to use it. In a
command, `$ARGUMENTS` is replaced by what you type after its name.

A working example is in [examples/plugins/git-notes](../examples/plugins/git-notes).
