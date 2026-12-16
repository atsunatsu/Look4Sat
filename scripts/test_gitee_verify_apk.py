import hashlib
import os
import unittest
from unittest.mock import patch

import gitee_verify_apk as verify


class VerifyTests(unittest.TestCase):
    def test_pinned_transfer_ignores_stage_and_never_calls_mirror(self):
        with patch.dict(os.environ, {"LOOK4SAT_STAGE_DIR": "/missing"}), patch(
            "gitee_release_mirror.mirror"
        ) as mirror, patch.object(verify, "ranged_apk", return_value=b"bad") as fetch:
            self.assertEqual(verify.main(), 1)
            fetch.assert_called_once_with(864118771, 10940223)
            mirror.assert_not_called()

    def test_both_size_and_digest_are_required(self):
        with patch.object(verify, "SIZE", 3), patch.object(
            verify, "SHA256", hashlib.sha256(b"apk").hexdigest()
        ), patch.object(verify, "ranged_apk", side_effect=[b"apk", b"bad", b"ap"]):
            self.assertEqual([verify.main() for _ in range(3)], [0, 1, 1])
