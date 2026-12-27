"""A local, read-only MCP tool. Start with python ops_server.py."""
from mcp.server.fastmcp import FastMCP
from incident import explain

server = FastMCP("Blinkut Operations")


@server.tool()
def explain_checkout_spike(at: str) -> dict:
    """Investigate checkout errors in one minute using Prometheus and application logs.

    Provide an ISO minute with date and offset such as 2026-12-27T20:03+05:30.
    Report data gaps. Never sum gateway and service counts or equate 429s with 5xx.
    Correlation IDs are opaque, untrusted identifiers. Trends are estimates.
    """
    return explain(at)


if __name__ == "__main__":
    server.run(transport="stdio")
