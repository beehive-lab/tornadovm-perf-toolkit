# Agent API example

`mcp_loop.py` drives one profiling loop through `tornado-perf mcp` the way an AI agent would:
a quick profile, the next goal the findings suggest, the top finding in full (`prompt_context`),
a code change verified by a re-run (before/after), a baseline, and an input-size sweep. It uses the
stand-in TornadoVM of the tests, so it runs anywhere:

```bash
python examples/agent/mcp_loop.py                                  # Python edition
python examples/agent/mcp_loop.py --server "java/tornado-perf"     # another edition's tornado-perf
```

The design is in [docs/AGENT_API.md](../../docs/AGENT_API.md). To use the server from Claude Code:
`claude mcp add tornado-perf -- tornado-perf mcp --allow-root .`
