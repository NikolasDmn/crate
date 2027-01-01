"""One way of telling whether two spellings name the same song."""

import pytest

from crate import matching


@pytest.mark.parametrize("a, b", [
    ("The Weeknd", "the-weeknd"), ("Beyoncé", "Beyonce"), ("Μελίνα Ασλανίδου", "ΜΕΛΙΝΑ ΑΣΛΑΝΙΔΟΥ"),
    ("Ёлка", "ЕЛКА"), ("ＹＯＡＳＯＢＩ", "yoasobi"), ("Don't Stop!", "dont stop"),
])
def test_spellings_of_one_name_are_equal(a, b):
    assert matching.normalize(a) == matching.normalize(b) != ""


@pytest.mark.parametrize("a, b", [("が", "か"), ("夜に駆ける", "群青"), ("Καλημέρα", "Καληνύχτα")])
def test_other_names_are_not(a, b):
    assert matching.normalize(a) != matching.normalize(b)


def test_titles_without_their_extras():
    assert matching.normalize_title("Espresso (Official Audio)") == matching.normalize_title("espresso")
    assert matching.normalize_title("One (X Remix)") != matching.normalize_title("One")
    assert matching.normalize_title("With or Without You") == "withorwithoutyou"


def test_a_greek_song_is_found_in_the_library():
    """Its name used to turn into nothing, and nothing is never a match."""
    def same(title, length=200_000):
        return matching.compare(title_a="Φιλαράκι (Official Video)", artist_a="Ελένη - Topic", duration_a=200_500, title_b=title,
                                artist_b="ΕΛΕΝΗ", duration_b=length, tolerance_ms=3000).matched
    assert same("Φιλαρακι")
    assert not same("Άλλο") and not same("Φιλαράκι (Live)") and not same("Φιλαράκι", 220_000)
