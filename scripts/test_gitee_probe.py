import io
import unittest
from contextlib import redirect_stdout
from unittest.mock import patch

import gitee_probe as probe


class ProbeTests(unittest.TestCase):
    def test_metadata_or_invalid_range_never_reads_body(self):
        for status, headers in [
            (200, {"Content-Type": "application/json"}),
            (200, {}),
            (206, {"Content-Range": "bytes 1048576-1081343/2000001"}),
            (206, {"Content-Range": "bytes 1048576-1081342/2000000"}),
        ]:
            with patch.object(probe, "build_opener") as opener, redirect_stdout(io.StringIO()) as log:
                response = opener.return_value.open.return_value.__enter__.return_value
                response.status = status
                response.headers = headers
                self.assertIsNone(probe.fetch("https://api.github.com/test?secret=hidden", 2000000))
                response.read1.assert_not_called()
                self.assertNotIn("hidden", log.getvalue())
                self.assertEqual("JSON" in log.getvalue(), "Content-Type" in headers)

    def test_network_errors_hide_signed_query(self):
        with patch.object(probe, "build_opener") as opener, redirect_stdout(io.StringIO()) as log:
            opener.return_value.open.side_effect = probe.URLError(TimeoutError("hidden"))
            self.assertIsNone(probe.fetch("https://github.com/test?secret=hidden", 2000000))
            self.assertIn("TimeoutError", log.getvalue())
            self.assertNotIn("hidden", log.getvalue())
