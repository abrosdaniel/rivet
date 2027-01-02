import os
from pathlib import Path
import sys
import unittest
from unittest.mock import patch, MagicMock

sys.path.insert(0, str(Path(__file__).resolve().parents[1]))
import rivet_mcp as m


class RivetMcp(unittest.TestCase):
    def test_contract_coverage(self):
        omitted = set()
        for url, methods in m.SPEC["paths"].items():
            for method in methods:
                if method == "options":
                    continue
                route = method.upper() + " " + url
                if route in m.ROUTES:
                    self.assertIn("operation", m.rivet_api_describe(route))
                else:
                    omitted.add(route)
        self.assertEqual(omitted, {"POST /api/v1/" + key for key in
                                  ("sessions/link", "sessions/password", "sessions/exchange", "websocket/tickets")})

    @patch.dict(os.environ, {}, clear=True)
    def test_read_only(self):
        with self.assertRaises(ValueError):
            m.rivet_api_write("POST /api/v1/groups", {})
        with self.assertRaises(ValueError):
            m.rivet_api_read("POST /api/v1/groups")
        with self.assertRaises(ValueError):
            m.rivet_command("snapshot", "stats")
        with self.assertRaises(KeyError):
            m.rivet_api_read("GET /api/v1/sessions/password")

    @patch.dict(os.environ, {"RIVET_ORIGIN": "http://example.org"}, clear=True)
    def test_address(self):
        with self.assertRaises(ValueError):
            m.rivet_api_read("GET /api/v1/server/status")
        for value in ("..", "../groups", "%2e%2e", "1?session=bad", "x#y"):
            with self.assertRaisesRegex(ValueError, "path segment"):
                m.rivet_api_read("GET /api/v1/groups/{id}", {"id": value})
        with self.assertRaisesRegex(ValueError, "parameters"):
            m.rivet_api_read("GET /api/v1/groups", query={"token": "invalid"})

    @patch.dict(os.environ, {"RIVET_ORIGIN": "https://example.org", "RIVET_MCP_WRITE": "1"}, clear=True)
    @patch("http.client.HTTPSConnection")
    def test_write_once(self, transport):
        route = "POST /api/v1/groups"
        with self.assertRaisesRegex(ValueError, "session"):
            m.rivet_api_write(route, {})
        transport.assert_not_called()
        response = MagicMock(status=200)
        response.read.return_value = b'{"ok":true}'
        transport.return_value.getresponse.return_value = response
        with patch.dict(os.environ, {"RIVET_SESSION": "fixture"}):
            self.assertTrue(m.rivet_api_write(route, {"id": 1})["data"]["ok"])
            transport.return_value.request.assert_called_once()
            response.status = 307
            with self.assertRaises(ValueError):
                m.rivet_api_write(route, {})
            self.assertEqual(transport.return_value.request.call_count, 2)
