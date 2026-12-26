from unittest import TestCase

from parser import records


class ParserTest(TestCase):
    def test_existing(self):
        self.assertEqual(records("first\nsecond"), ["first", "second"])
