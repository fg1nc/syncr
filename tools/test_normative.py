import unittest

import normative


def check(body, normative_document=True, boilerplate=True):
    text = (normative.BOILERPLATE + "\n" if boilerplate else "") + body
    return normative.violations("EXAMPLE.md", text, normative_document)


def reasons(body, **kwargs):
    return [reason for _, reason, _ in check(body, **kwargs)]


class NormativeTest(unittest.TestCase):
    def test_uppercase_keyword_under_the_boilerplate_is_the_point(self):
        self.assertEqual([], check("A provider MUST NOT rename a committed object.\n"))
        self.assertEqual([], check("An adapter MAY use rename internally.\n"))

    def test_lowercase_modal_is_reported_with_its_line(self):
        found = check("first line\n\nA provider must not rename it.\n")
        self.assertEqual(1, len(found))
        number, reason, excerpt = found[0]
        self.assertEqual(10, number)
        self.assertIn("MUST NOT", reason)
        self.assertIn("A provider must not rename it.", excerpt)

    def test_a_keyword_binds_only_in_all_capitals(self):
        found = check("Must not rename a committed object.\n")
        self.assertEqual(1, len(found))
        self.assertIn("MUST NOT", found[0][1])

    def test_prose_words_are_offered_a_rewording(self):
        self.assertIn("can, might or will", reasons("The object may already exist.\n")[0])

    def test_one_spelling_per_requirement_level(self):
        self.assertIn("write MUST", reasons("A provider shall refuse it.\n")[0])
        self.assertIn("write MUST", reasons("A provider SHALL refuse it.\n")[0])
        for word in ("REQUIRED", "RECOMMENDED", "OPTIONAL"):
            self.assertIn("syncr's keywords", reasons(f"The field is {word}.\n")[0])

    def test_lowercase_required_is_ordinary_prose(self):
        self.assertEqual([], check("No credentials are required, and delete is optional.\n"))

    def test_may_not_is_refused_as_ambiguous(self):
        self.assertIn("MUST NOT", reasons("A provider may not overwrite it.\n")[0])

    def test_a_normative_document_without_the_boilerplate_fails_at_line_one(self):
        found = check("A provider MUST NOT rename it.\n", boilerplate=False)
        self.assertEqual(1, found[0][0])
        self.assertIn("no RFC 2119 boilerplate", found[0][1])

    def test_a_guide_borrowing_a_keyword_needs_the_boilerplate_too(self):
        found = check("A provider MUST NOT rename it.\n", normative_document=False,
                      boilerplate=False)
        self.assertEqual(1, len(found))
        self.assertIn("boilerplate", found[0][1])

    def test_a_guide_keeps_its_ordinary_prose(self):
        self.assertEqual([], check("The object may already exist.\n",
                                   normative_document=False, boilerplate=False))

    def test_code_and_link_targets_are_not_ours_to_reword(self):
        self.assertEqual([], check("```\nif (may) { must(); }\n```\n"))
        self.assertEqual([], check("Call `mustClose()` when done.\n"))
        self.assertEqual([], check("See [the guide](https://example.invalid/may-not).\n"))

    def test_an_unclosed_fence_does_not_silence_the_rest_of_the_file(self):
        body = "```\ncode may go here\n```\nA provider must refuse it.\n"
        self.assertEqual(1, len(check(body)))

    def test_the_ignore_comment_exempts_one_line_only(self):
        body = ("<!-- normative: ignore -->\n"
                "> quoted: \"the server may close the connection\"\n"
                "A provider must refuse it.\n")
        found = check(body)
        self.assertEqual(1, len(found))
        self.assertIn("A provider must refuse it.", found[0][2])

    def test_the_boilerplate_itself_survives_its_own_rules(self):
        self.assertEqual([], check(""))

    def test_the_normative_documents_are_named_and_present(self):
        self.assertTrue(normative.NORMATIVE)
        for name in normative.NORMATIVE:
            self.assertTrue((normative.DOCS / name).is_file(), name)


if __name__ == "__main__":
    unittest.main()
