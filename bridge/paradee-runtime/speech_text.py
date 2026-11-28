"""Text clean-up and sentence pieces for Mac read-aloud. Standard library only.

The Watch already strips Markdown. This handles what is left in chat replies that a voice reads badly: links,
file names, identifiers, symbols and emoji. Numbers, dates, money and abbreviations are left to the phoneme front end.
"""
import re
import unicodedata

PIECE_MAX = 200     # characters; a longer sentence is cut at clause punctuation, then at a space
_URL = re.compile(r"\b(?:https?://|www\.)[^\s<>()\[\]]+", re.I)
_PATH = re.compile(
    r"(?<![\w/])(?:~|\.{1,2})?/(?:[\w.\-@+ ]+/)+[\w.\-@+]+"                        # /usr/bin/x, ~/Library/App Support/x
    r"|(?<![\w/])(?:[\w.\-@+]+/){2,}[\w.\-@+]+"                                     # src/ui/Screen.kt
    r"|(?<![\w/])(?:[\w.\-@+]+/)+[\w\-@+]+\.[A-Za-z][A-Za-z0-9]{0,4}\b")            # docs/FAQ.md
_ABBREVIATIONS = (("e.g.", "for example"), ("i.e.", "that is"), ("etc.", "and so on"), ("vs.", "versus"))
_SENTENCE_ABBREV = ("mr.", "mrs.", "ms.", "dr.", "st.", "no.", "vs.", "approx.", "inc.", "ltd.")
_CAMEL = re.compile(r"(?<=[a-z0-9])(?=[A-Z])|(?<=[A-Z])(?=[A-Z][a-z])")
_FILE_DOT = re.compile(r"(?<=[A-Za-z0-9])\.(?=[a-z][a-z0-9]{1,5}\b)")
_SPACED = re.compile(r"[ \t ]+")
_KEEP = re.compile(r"[^\w\s.,!?;:'\"()\-–—…%$€£&+=/@#*<>\[\]]", re.UNICODE)


def clean(text: str) -> str:
    """One line of plain, speakable text."""
    t = unicodedata.normalize("NFKC", text).replace("‘", "'").replace("’", "'")
    t = t.replace("“", '"').replace("”", '"')
    t = _URL.sub(" link ", t)
    for short, spoken in _ABBREVIATIONS:
        t = re.sub(r"(?<![\w.])" + re.escape(short), spoken, t, flags=re.I)
    t = _PATH.sub(lambda m: " " + _spoken_path(m.group(0)) + " ", t)
    t = re.sub(r"`+|\*{1,3}|(?<!\w)_|_(?!\w)", " ", t)           # leftover Markdown marks
    t = re.sub(r"(?m)^\s*(?:#{1,6}|>+|[-*•]\s)\s*", "", t)        # heading, quote and bullet markers
    t = _identifiers(t)
    t = _FILE_DOT.sub(" dot ", t)
    t = t.replace("&", " and ").replace("=>", " to ").replace("->", " to ")
    t = re.sub(r"\s=\s", " equals ", t)
    t = re.sub(r"\s\+\s", " plus ", t)
    t = re.sub(r"[<>\[\]{}|\\^~#*@]+", " ", t)
    t = "".join(c for c in t if unicodedata.category(c)[0] in "LNPZSC" and unicodedata.category(c) not in ("So", "Sk", "Cs", "Co", "Cn", "Cf"))
    t = _KEEP.sub(" ", t)
    t = re.sub(r"\s*\n+\s*", ". ", t.strip()) if "\n" in t else t
    t = re.sub(r"([.!?])\s*\.", r"\1", t)
    t = _SPACED.sub(" ", t)
    return re.sub(r"\s+([,.;:!?])", r"\1", t).strip()


def _spoken_path(path: str) -> str:
    """A path as its last two parts, which is what a listener needs, not every folder."""
    parts = [p for p in re.split(r"/+", path) if p and p not in ("~", ".", "..")]
    return " ".join(parts[-2:]) if parts else ""


def _identifiers(t: str) -> str:
    """snake_case, kebab-case in code-looking words and camelCase become separate words."""
    def word(m):
        w = m.group(0)
        if "_" in w:
            return w.replace("_", " ")
        if re.search(r"[a-z0-9][A-Z]", w):
            return _CAMEL.sub(" ", w)
        return w
    return re.sub(r"\b[A-Za-z0-9]+(?:_[A-Za-z0-9]+)+\b|\b[a-z0-9]+(?:[A-Z][a-z0-9]*)+\b", word, t)


def _cut(sentence: str, limit: int):
    while len(sentence) > limit:
        window = sentence[: limit + 1]
        cut = max(window.rfind(c) for c in (",", ";", ":", " — ", " - ")) + 1
        if cut < limit // 3:
            cut = window.rfind(" ")
        if cut < 1:
            cut = limit
        yield sentence[:cut].strip()
        sentence = sentence[cut:].strip()
    if sentence:
        yield sentence


def pieces(text: str, limit: int = PIECE_MAX):
    """Sentences of at most `limit` characters, in reading order."""
    cleaned = clean(text)
    held = ""
    for sentence in re.split(r"(?<=[.!?…])\s+", cleaned):
        sentence = (held + " " + sentence).strip() if held else sentence.strip()
        held = ""
        if sentence.lower().endswith(_SENTENCE_ABBREV):   # "Dr." or "No." does not end a sentence
            held = sentence
            continue
        if any(ch.isalnum() for ch in sentence):
            yield from _cut(sentence, limit)
    if held and any(ch.isalnum() for ch in held):
        yield from _cut(held, limit)
