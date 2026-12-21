"""Build the independent English note type with one removable example."""
from pathlib import Path
import sys

import genanki

ROOT = Path(__file__).resolve().parent
NAMES = """Expression ExpressionFurigana ExpressionReading ExpressionAudio SelectionText
MainDefinition DefinitionPicture Sentence SentenceFurigana SentenceAudio Picture Glossary
Hint IsWordAndSentenceCard IsClickCard IsSentenceCard IsAudioCard PitchPosition
PitchCategories Frequency FreqSort MiscInfo ContextNote ShortSentence""".split()


def source(name):
    return (ROOT / name).read_text(encoding="utf-8")


def build(output):
    model = genanki.Model(
        1797625164281, "Lapis-EN",
        fields=[{"name": name, "font": "Segoe UI", "size": 22 if name == "Expression" else 16} for name in NAMES],
        templates=[{"name": "Mining", "qfmt": source("front.html"), "afmt": source("back.html")}],
        css=source("styling.css"),
    )
    deck = genanki.Deck(1797625164282, "Lapis-EN")
    example = {
        "Expression": "take off",
        "ExpressionReading": "/teɪk ɔːf/",
        "Sentence": "The plane <b>took off</b> just before sunrise.",
        "SelectionText": '<div class="yomitan-glossary" data-hoshi-single-sense="true">To leave the ground and begin to fly.<br>起飞</div>',
        "MainDefinition": '<div class="yomitan-glossary"><ol><li data-dictionary="Example"><i>(Example)</i> <span>① 起飞<br>② 脱下衣物</span></li></ol></div>',
        "Glossary": '<div class="yomitan-glossary"><ol><li data-dictionary="Example"><i>(1, Example)</i> <span>① 起飞<br>② 脱下衣物</span></li><li data-dictionary="Example EN–JA"><i>(Example EN–JA)</i> <span>離陸する、脱ぐ</span></li></ol></div>',
        "MiscInfo": "Lapis-EN · Example",
    }
    deck.add_note(genanki.Note(
        model=model, fields=[example.get(name, "") for name in NAMES],
        guid=genanki.guid_for("Lapis-EN", "example-v1"), tags=["Lapis_EN_sample"],
    ))
    genanki.Package(deck).write_to_file(str(output))


if __name__ == "__main__":
    build(sys.argv[1] if len(sys.argv) > 1 else ROOT / "Lapis-EN.apkg")
