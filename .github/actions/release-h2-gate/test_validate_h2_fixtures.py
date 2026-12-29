import unittest
from pathlib import Path

from validate_h2_fixtures import uses_h2_memory, validate_fixtures


class H2FixtureValidationTests(unittest.TestCase):
    def test_accepts_direct_and_ojp_wrapped_in_memory_urls(self):
        self.assertTrue(uses_h2_memory("jdbc:h2:mem:test;DB_CLOSE_DELAY=-1"))
        self.assertTrue(uses_h2_memory("jdbc:ojp[localhost:1059]_h2:mem:test"))
        self.assertTrue(uses_h2_memory("jdbc:ojp[localhost:1059]_jdbc:h2:mem:test"))

    def test_rejects_file_and_non_h2_backends(self):
        self.assertFalse(uses_h2_memory("jdbc:h2:~/test"))
        self.assertFalse(uses_h2_memory("jdbc:h2:file:./test"))
        self.assertFalse(uses_h2_memory("jdbc:ojp[localhost:1059]_postgresql://db/test"))

    def test_repository_l1_fixtures_are_memory_only(self):
        root = Path(__file__).resolve().parents[3]
        self.assertEqual([], validate_fixtures(root, "all"))


if __name__ == "__main__":
    unittest.main()
