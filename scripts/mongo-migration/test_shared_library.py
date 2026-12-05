import unittest

from fastapi import HTTPException

from shared_library import merge_item, validate_request


def playlist(title, *songs):
    return {
        "syncId": "test-playlist",
        "title": title,
        "inLibrary": 10,
        "youtubePlaylistId": None,
        "youtube_sync_state": 0,
        "entries": [{"songId": song, "inPlaylist": 20} for song in songs],
    }


class SharedLibraryTest(unittest.TestCase):
    def test_two_devices_converge_without_dropping_concurrent_additions(self):
        baseline = playlist("Mix", "one", "two")
        phone = playlist("Phone rename", "one", "two", "three")
        desktop = playlist("Mix", "one", "four")
        result = merge_item("local_playlist", baseline, desktop, phone)
        self.assertEqual(result, playlist("Phone rename", "one", "four", "three"))
        self.assertEqual(merge_item("local_playlist", baseline, desktop, result), result)

    def test_deletion_from_stale_device_preserves_newer_edit(self):
        baseline = playlist("Before", "one")
        edited = playlist("After", "one")
        self.assertEqual(merge_item("local_playlist", baseline, None, edited), edited)
        self.assertIsNone(merge_item("local_playlist", edited, None, edited))
        self.assertIsNone(merge_item("local_playlist", baseline, edited, None))

    def test_unrelated_offline_updates_preserve_other_fields(self):
        baseline = {"id": "p", "title": "Original", "liked": 0}
        offline = {**baseline, "liked": 1}
        cloud = {**baseline, "title": "Edited"}
        self.assertEqual(merge_item("playlist", baseline, offline, cloud), {**cloud, "liked": 1})

    def test_rejects_fields_outside_the_shared_schema(self):
        item = {**playlist("Mix"), "cookie": "synthetic"}
        with self.assertRaises(HTTPException) as error:
            validate_request({
                "device": "6f21e17e-b31a-4ceb-becb-9febbf9d15aa",
                "revision": None,
                "changes": {"local_playlist": {'["test-playlist"]': {"before": None, "after": item}}},
            })
        self.assertEqual(error.exception.status_code, 422)


if __name__ == "__main__":
    unittest.main()
