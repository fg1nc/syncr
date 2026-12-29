import unittest

import costmodel


class CostModelTest(unittest.TestCase):
    def test_wire_size_limits_and_payload(self):
        self.assertEqual(1 * costmodel.MIB - costmodel.OVERHEAD, costmodel.payload(1 * costmodel.MIB))
        with self.assertRaises(ValueError):
            costmodel.payload(128 * costmodel.KIB)
        with self.assertRaises(ValueError):
            costmodel.payload(1 * costmodel.MIB + 1)

    def test_bucket_boundaries_start_at_sequence_one(self):
        self.assertEqual((1,), costmodel.bucket_counts(1))
        self.assertEqual((999,), costmodel.bucket_counts(999))
        self.assertEqual((999, 1), costmodel.bucket_counts(1000))
        self.assertEqual((999, 1000, 1), costmodel.bucket_counts(2000))

    def test_distribute_never_invents_empty_actor(self):
        self.assertEqual((), costmodel.distribute(0))
        self.assertEqual((4, 3, 3), costmodel.distribute(10))

    def test_packing_keeps_tails_indivisible(self):
        self.assertEqual(2, costmodel.pack_objects([6, 6], 10))
        self.assertEqual(1, costmodel.pack_objects([6, 4], 10))
        self.assertEqual(2, costmodel.pack_objects([6, 5], 10))

    def test_root_capacity_marks_large_publication_unuploadable(self):
        result = costmodel.publication(256 * costmodel.KIB, costmodel.CORPUS_SIZES, packed=False)
        self.assertFalse(result.valid)
        self.assertGreater(result.root_bytes, costmodel.payload(256 * costmodel.KIB))

    def test_listing_pages_are_integer_and_dropbox_pages_children(self):
        dirs = costmodel.directories("actor buckets", 1000)
        local = costmodel.listing_cost("filesystem", dirs)
        dropbox = costmodel.listing_cost("Dropbox", dirs)
        self.assertEqual(7, local.calls)
        self.assertEqual(7, dropbox.calls)
        self.assertGreaterEqual(dropbox.entries, 1000)

    def test_each_author_has_its_own_checkpoint(self):
        gets, pages = costmodel.bootstrap_cost(1050, checkpoint=True)
        self.assertEqual(3, pages)
        self.assertEqual(1 + 3 * 3 + 3 + 3 * 50, gets)
        with self.assertRaises(ValueError):
            costmodel.bootstrap_cost(50, checkpoint=True)


if __name__ == "__main__":
    unittest.main()
