#include <algorithm>
#include <chrono>
#include <cstdint>
#include <cstdio>
#include <cstdlib>
#include <filesystem>
#include <fstream>
#include <iostream>
#include <ranges>
#include <string>
#include <string_view>
#include <utility>
#include <vector>

#include "hoshidicts/importer.hpp"
#include "hoshidicts/language.hpp"
#include "hoshidicts/lookup.hpp"
#include "hoshidicts/query.hpp"

namespace {

int g_failures = 0;

void expect(bool condition, std::string_view message, int line) {
  if (!condition) {
    std::cerr << "FAIL (line " << line << "): " << message << "\n";
    ++g_failures;
  }
}

#define EXPECT(cond, msg) expect((cond), (msg), __LINE__)

bool has_deinflection(const std::vector<DeinflectionResult>& results, std::string_view text) {
  return std::ranges::any_of(results, [&](const DeinflectionResult& r) { return r.text == text; });
}

bool has_preprocessed(const std::vector<TextVariant>& variants, std::string_view text) {
  return std::ranges::any_of(variants, [&](const TextVariant& v) { return v.text == text; });
}

uint32_t crc32_bytes(std::string_view data) {
  uint32_t crc = 0xFFFFFFFFu;
  for (unsigned char byte : data) {
    crc ^= byte;
    for (int bit = 0; bit < 8; ++bit) {
      crc = (crc & 1u) != 0 ? (crc >> 1) ^ 0xEDB88320u : (crc >> 1);
    }
  }
  return crc ^ 0xFFFFFFFFu;
}

void write_u16(std::string& out, uint16_t v) {
  out.push_back(static_cast<char>(v & 0xFFu));
  out.push_back(static_cast<char>((v >> 8) & 0xFFu));
}

void write_u32(std::string& out, uint32_t v) {
  out.push_back(static_cast<char>(v & 0xFFu));
  out.push_back(static_cast<char>((v >> 8) & 0xFFu));
  out.push_back(static_cast<char>((v >> 16) & 0xFFu));
  out.push_back(static_cast<char>((v >> 24) & 0xFFu));
}

// Minimal uncompressed (STORE) ZIP writer so CTest runs standalone without external tools.
void write_store_zip(const std::filesystem::path& path,
                     const std::vector<std::pair<std::string, std::string>>& entries) {
  std::string body;
  std::string central;
  for (const auto& [name, content] : entries) {
    const uint32_t offset = static_cast<uint32_t>(body.size());
    const uint32_t crc = crc32_bytes(content);
    const uint32_t size = static_cast<uint32_t>(content.size());
    const uint16_t name_len = static_cast<uint16_t>(name.size());

    // Local file header
    write_u32(body, 0x04034B50u);
    write_u16(body, 20);
    write_u16(body, 0);
    write_u16(body, 0);  // STORE
    write_u16(body, 0);
    write_u16(body, 0);
    write_u32(body, crc);
    write_u32(body, size);
    write_u32(body, size);
    write_u16(body, name_len);
    write_u16(body, 0);
    body.append(name);
    body.append(content);

    // Central directory header
    write_u32(central, 0x02014B50u);
    write_u16(central, 20);
    write_u16(central, 20);
    write_u16(central, 0);
    write_u16(central, 0);
    write_u16(central, 0);
    write_u16(central, 0);
    write_u32(central, crc);
    write_u32(central, size);
    write_u32(central, size);
    write_u16(central, name_len);
    write_u16(central, 0);
    write_u16(central, 0);
    write_u16(central, 0);
    write_u16(central, 0);
    write_u32(central, 0);
    write_u32(central, offset);
    central.append(name);
  }
  const uint32_t central_offset = static_cast<uint32_t>(body.size());
  const uint32_t central_size = static_cast<uint32_t>(central.size());
  body.append(central);

  // End of central directory
  write_u32(body, 0x06054B50u);
  write_u16(body, 0);
  write_u16(body, 0);
  write_u16(body, static_cast<uint16_t>(entries.size()));
  write_u16(body, static_cast<uint16_t>(entries.size()));
  write_u32(body, central_size);
  write_u32(body, central_offset);
  write_u16(body, 0);

  std::ofstream out(path, std::ios::binary | std::ios::trunc);
  out.write(body.data(), static_cast<std::streamsize>(body.size()));
}

void test_english_preprocessor() {
  const auto& en = language::get("en");

  const auto curly = en.preprocess("Can\xe2\x80\x99t");
  EXPECT(has_preprocessed(curly, "can't"), "curly apostrophe should normalize to ASCII can't");

  const auto nbsp = en.preprocess("Gave\xc2\xa0up");
  EXPECT(has_preprocessed(nbsp, "gave up"), "NBSP should normalize to ASCII space");

  const auto plain = en.preprocess("walk");
  EXPECT(plain.size() == 2 && has_preprocessed(plain, "walk") && has_preprocessed(plain, "Walk"),
         "plain lowercase ASCII should not generate extra typography variants");
}

void test_irregular_and_blocking() {
  const auto& en = language::get("en");

  // Irregular verbs (past, past participle, past/participle, present)
  EXPECT(has_deinflection(en.deinflect("went"), "go"), "went -> go");
  EXPECT(has_deinflection(en.deinflect("taken"), "take"), "taken -> take");
  EXPECT(has_deinflection(en.deinflect("made"), "make"), "made -> make");
  EXPECT(has_deinflection(en.deinflect("was"), "be"), "was -> be");
  EXPECT(has_deinflection(en.deinflect("has"), "have"), "has -> have");

  // Negative contractions & chaining
  EXPECT(has_deinflection(en.deinflect("didn't"), "do"), "didn't -> do");
  EXPECT(has_deinflection(en.deinflect("hasn't"), "have"), "hasn't -> have");
  EXPECT(has_deinflection(en.deinflect("can't"), "can"), "can't -> can");
  EXPECT(!has_deinflection(en.deinflect("can't"), "ca"), "can't must not strip to ca");
  EXPECT(has_deinflection(en.deinflect("won't"), "will"), "won't -> will");
  EXPECT(!has_deinflection(en.deinflect("won't"), "wo"), "won't must not strip to wo");

  // Irregular plural & compounds & possessive chaining
  EXPECT(has_deinflection(en.deinflect("children"), "child"), "children -> child");
  EXPECT(has_deinflection(en.deinflect("children's"), "child"), "children's -> child");
  EXPECT(has_deinflection(en.deinflect("firemen"), "fireman"), "firemen -> fireman");
  EXPECT(has_deinflection(en.deinflect("mice"), "mouse"), "mice -> mouse");
  EXPECT(has_deinflection(en.deinflect("criteria"), "criterion"), "criteria -> criterion");

  // Irregular comparative / superlative + blocksRegular
  const auto better = en.deinflect("better");
  EXPECT(has_deinflection(better, "good"), "better -> good");
  EXPECT(has_deinflection(better, "well"), "better -> well");
  EXPECT(!has_deinflection(better, "bett"), "better must not strip to bett");
  EXPECT(!has_deinflection(better, "bet"), "better must not strip to bet");

  const auto best = en.deinflect("best");
  EXPECT(has_deinflection(best, "good"), "best -> good");
  EXPECT(!has_deinflection(best, "b"), "best must not strip -est to b");

  // blocksRegular prevents verb 3sg stripping of has/was (noun plural NP is separate)
  const auto has_res = en.deinflect("has");
  const uint32_t v_cond = en.pos_to_conditions({"v"});
  const bool ha_as_verb = std::ranges::any_of(has_res, [&](const DeinflectionResult& r) {
    return r.text == "ha" && (r.conditions & v_cond) != 0;
  });
  EXPECT(!ha_as_verb, "has must not produce ha under verb conditions");
}

void test_stem_exclude_and_double_inflection() {
  const auto& en = language::get("en");

  // BUG-5904 spelling legality checks
  const auto used = en.deinflect("used");
  EXPECT(has_deinflection(used, "use"), "used -> use");
  EXPECT(!has_deinflection(used, "us"), "used must not deinflect to us");

  const auto bigger = en.deinflect("bigger");
  EXPECT(has_deinflection(bigger, "big"), "bigger -> big");
  EXPECT(!has_deinflection(bigger, "bigg"), "bigger must not deinflect to bigg");
  EXPECT(!has_deinflection(bigger, "bigge"), "bigger must not deinflect to bigge");

  const auto hoped = en.deinflect("hoped");
  EXPECT(has_deinflection(hoped, "hope"), "hoped -> hope");
  EXPECT(!has_deinflection(hoped, "hop"), "hoped must not deinflect to hop");

  const auto sunny = en.deinflect("sunny");
  EXPECT(has_deinflection(sunny, "sun"), "sunny -> sun");
  EXPECT(!has_deinflection(sunny, "sunn"), "sunny must not deinflect to sunn");
  EXPECT(!has_deinflection(sunny, "sunne"), "sunny must not deinflect to sunne");

  // Doubled consonant wholeWord exceptions
  EXPECT(has_deinflection(en.deinflect("added"), "add"), "added -> add");
  EXPECT(has_deinflection(en.deinflect("egged"), "egg"), "egged -> egg");
  EXPECT(has_deinflection(en.deinflect("odder"), "odd"), "odder -> odd");
  EXPECT(has_deinflection(en.deinflect("oddest"), "odd"), "oddest -> odd");
  EXPECT(has_deinflection(en.deinflect("putting"), "putt"), "putting -> putt");
  EXPECT(has_deinflection(en.deinflect("putting"), "put"), "putting -> put");

  // BUG-6173 prevent double verb stripping (both direct and across prefix rules)
  const auto singing = en.deinflect("singing");
  EXPECT(has_deinflection(singing, "sing"), "singing -> sing");
  EXPECT(!has_deinflection(singing, "s"), "singing must not double-strip to s");

  const auto unseeded = en.deinflect("unseeded");
  EXPECT(has_deinflection(unseeded, "seed"), "unseeded -> seed");
  EXPECT(!has_deinflection(unseeded, "see"), "unseeded must not double-strip across un- to see");
}

void test_phrasal_interposed_and_placeholders() {
  const auto& en = language::get("en");

  // Irregular phrasal verbs & general multi-word verb/noun heads
  EXPECT(has_deinflection(en.deinflect("gave up"), "give up"), "gave up -> give up");
  EXPECT(has_deinflection(en.deinflect("given up"), "give up"), "given up -> give up");
  EXPECT(has_deinflection(en.deinflect("took it off"), "take off"), "took it off -> take off");
  EXPECT(has_deinflection(en.deinflect("picked it up"), "pick up"), "picked it up -> pick up");
  EXPECT(has_deinflection(en.deinflect("broke the ice"), "break the ice"), "broke the ice -> break the ice");
  EXPECT(has_deinflection(en.deinflect("made the front pages"), "make the front page"),
         "made the front pages -> make the front page");
  EXPECT(has_deinflection(en.deinflect("birds of prey"), "bird of prey"), "birds of prey -> bird of prey");
  EXPECT(has_deinflection(en.deinflect("men of war"), "man of war"), "men of war -> man of war");

  // BUG-6171 interposed object guards
  EXPECT(!has_deinflection(en.deinflect("was hauled up"), "be up"), "was hauled up must not reduce to be up");
  EXPECT(!has_deinflection(en.deinflect("the caribou took off"), "the off"),
         "the caribou took off must not reduce to the off");
  EXPECT(!has_deinflection(en.deinflect("picked it upstairs"), "pick upstairs"),
         "particle match must be whole-token, not prefix of upstairs");
  EXPECT(!has_deinflection(en.deinflect("dropped a b c d e up"), "drop up"),
         "interposed object > 4 words must be rejected");
  EXPECT(has_deinflection(en.deinflect("dropped the big red box off"), "drop off"),
         "interposed object of 4 words should succeed");
  EXPECT(!has_deinflection(en.deinflect("kept cold, in"), "keep in"),
         "clause punctuation inside object must block interposed reduction");

  // Idiom pronoun placeholders
  const auto tracks = en.deinflect("covered his tracks");
  EXPECT(has_deinflection(tracks, "cover one's tracks"), "covered his tracks -> cover one's tracks");
  EXPECT(has_deinflection(tracks, "cover your tracks"), "covered his tracks -> cover your tracks");
  EXPECT(has_deinflection(tracks, "cover somebody's tracks"), "covered his tracks -> cover somebody's tracks");

  const auto dist = en.deinflect("drove me to distraction");
  EXPECT(has_deinflection(dist, "drive somebody to distraction"),
         "drove me to distraction -> drive somebody to distraction");

  const auto put_it = en.deinflect("put it off");
  EXPECT(has_deinflection(put_it, "put something off"), "put it off -> put something off");
  EXPECT(has_deinflection(put_it, "put off"), "put it off -> put off");

  EXPECT(has_deinflection(en.deinflect("helped himself to"), "help oneself to"),
         "helped himself to -> help oneself to");

  // requiresFollowingWord prevents trailing possessive from turning into one's -> one
  const auto trailing_his = en.deinflect("on his");
  EXPECT(!has_deinflection(trailing_his, "on one's"), "trailing possessive must not turn into one's");
  EXPECT(!has_deinflection(trailing_his, "on one"), "trailing possessive must not turn into one");

  // Bounded fanout on multi-pronoun input
  const auto multi = en.deinflect("told him his her them it myself");
  EXPECT(!multi.empty() && multi.size() <= 512, "fanout must stay strictly bounded");
}

class OwnedTempDir {
 public:
  OwnedTempDir() {
    const auto base = std::filesystem::temp_directory_path();
    const auto stamp = std::chrono::steady_clock::now().time_since_epoch().count();
    for (int attempt = 0; attempt < 1000; ++attempt) {
      const auto candidate =
          base / ("hoshi_en_native_test_" + std::to_string(stamp) + "_" + std::to_string(attempt));
      std::error_code ec;
      if (std::filesystem::create_directory(candidate, ec) && !ec) {
        path_ = candidate;
        owned_ = true;
        return;
      }
    }
  }

  OwnedTempDir(const OwnedTempDir&) = delete;
  OwnedTempDir& operator=(const OwnedTempDir&) = delete;

  ~OwnedTempDir() {
    if (owned_ && !path_.empty()) {
      std::error_code ec;
      std::filesystem::remove_all(path_, ec);
    }
  }

  bool owned() const { return owned_; }
  const std::filesystem::path& path() const { return path_; }

 private:
  std::filesystem::path path_;
  bool owned_ = false;
};

void test_lookup_and_redirect_guard() {
  const OwnedTempDir tmp;
  EXPECT(tmp.owned(), "failed to create unique temp directory");
  if (!tmp.owned()) {
    return;
  }
  const auto& tmp_dir = tmp.path();

  const auto zip_path = tmp_dir / "en_test.zip";
  const std::string index_json = R"({"title":"EnTest","revision":"1","format":3})";
  const std::string term_bank = R"([
    ["use","","","",0,["to employ"],1,""],
    ["us","","","",0,["pronoun us"],1,""],
    ["big","","","",0,["large"],1,""],
    ["bigg","","","",0,["barley"],1,""],
    ["bigge","","","",0,["surname"],1,""],
    ["can","","","v",0,["be able to"],1,""],
    ["give up","","","v",0,["surrender"],1,""],
    ["cover one's tracks","","","v",0,["hide evidence"],1,""],
    ["seed","","","v",0,[["see",["past participle"]],"to sow seeds"],1,""],
    ["see","","","v",0,["to perceive"],1,""],
    ["laden","","","",0,[["lade",["past participle"]]],1,""],
    ["lade","","","v",0,["to load cargo"],1,""],
    ["wend","","","",0,[["go",["past"]]],1,""],
    ["go","","","v",0,["to move"],1,""],
    ["colour","","","v",0,[["color",["alt-of"]]],1,""],
    ["color","","","v",0,["to tint"],1,""],
    ["食べる","たべる","","v1",0,[["食う",["past"]],"to eat"],1,""],
    ["食う","くう","","v5",0,["to eat rough"],1,""]
  ])";
  write_store_zip(zip_path, {{"index.json", index_json}, {"term_bank_1.json", term_bank}});

  const auto import_res = dictionary_importer::import(zip_path.string(), tmp_dir.string());
  EXPECT(import_res.success, "dictionary import failed: " + import_res.error);
  if (!import_res.success) {
    return;
  }

  DictionaryQuery query;
  query.add_term_dict((tmp_dir / "EnTest").string());

  const Lookup en_lookup(query, language::get("en"));

  // POS-less stemExclude check: matched == "used" hits "use", never "us"
  const auto used_res = en_lookup.lookup("used", 16, 32);
  EXPECT(std::ranges::any_of(used_res, [](const LookupResult& r) {
           return r.term.expression == "use" && r.matched == "used";
         }),
         "used -> use (matched=used)");
  EXPECT(std::ranges::none_of(used_res, [](const LookupResult& r) {
           return r.term.expression == "us" && r.matched == "used";
         }),
         "used must not match us with matched=used");

  const auto bigger_res = en_lookup.lookup("bigger", 16, 32);
  EXPECT(std::ranges::any_of(bigger_res, [](const LookupResult& r) {
           return r.term.expression == "big" && r.matched == "bigger";
         }),
         "bigger -> big");
  EXPECT(std::ranges::none_of(bigger_res, [](const LookupResult& r) {
           return (r.term.expression == "bigg" || r.term.expression == "bigge") && r.matched == "bigger";
         }),
         "bigger must not match bigg/bigge with matched=bigger");

  // Irregular phrasal verb + curly apostrophe + placeholder end-to-end (strict matched checks)
  const std::string curly_cant = "can\xe2\x80\x99t";
  const auto cant_res = en_lookup.lookup(curly_cant, 16, 32);
  EXPECT(std::ranges::any_of(cant_res, [&](const LookupResult& r) {
           return r.term.expression == "can" && r.matched == curly_cant;
         }),
         "can<curly apostrophe>t -> can (full matched)");

  const std::string gave_nbsp_up = "Gave\xc2\xa0up";
  const auto gave_res = en_lookup.lookup(gave_nbsp_up, 16, 32);
  EXPECT(std::ranges::any_of(gave_res, [&](const LookupResult& r) {
           return r.term.expression == "give up" && r.matched == gave_nbsp_up;
         }),
         "Gave<NBSP>up -> give up (full matched)");

  const auto tracks_res = en_lookup.lookup("Covered his tracks", 16, 32);
  EXPECT(std::ranges::any_of(tracks_res, [](const LookupResult& r) {
           return r.term.expression == "cover one's tracks" && r.matched == "Covered his tracks";
         }),
         "Covered his tracks -> cover one's tracks (full matched)");

  // BUG-6175 redirect guard on English session (strict matched checks)
  const auto seeded_res = en_lookup.lookup("seeded", 16, 32);
  EXPECT(std::ranges::any_of(seeded_res, [](const LookupResult& r) {
           return r.term.expression == "seed" && r.matched == "seeded";
         }),
         "seeded -> seed (full matched)");
  EXPECT(std::ranges::none_of(seeded_res, [](const LookupResult& r) {
           return r.term.expression == "see" && r.matched == "seeded";
         }),
         "seeded must not chain algorithmic past into inflection redirect see");

  // Prefix un- followed by first-time dictionary inflection redirect still works (unladen -> laden -> lade)
  const auto unladen_res = en_lookup.lookup("unladen", 16, 32);
  EXPECT(std::ranges::any_of(unladen_res, [](const LookupResult& r) {
           return r.term.expression == "lade" && r.matched == "unladen";
         }),
         "unladen -> laden -> lade [past participle] should follow after non-inflection un- prefix");

  // Exact match inflection redirect still works (wend -> go [past])
  const auto wend_res = en_lookup.lookup("wend", 16, 32);
  EXPECT(std::ranges::any_of(wend_res, [](const LookupResult& r) {
           return r.term.expression == "go" && r.matched == "wend";
         }),
         "exact wend -> go [past] redirect should still follow (full matched)");

  // Non-inflection redirect after algorithmic deinflection still works (coloured -> colour -> color [alt-of])
  const auto coloured_res = en_lookup.lookup("coloured", 16, 32);
  EXPECT(std::ranges::any_of(coloured_res, [](const LookupResult& r) {
           return r.term.expression == "color" && r.matched == "coloured";
         }),
         "coloured -> colour -> color [alt-of] should still follow (full matched)");

  // Japanese session redirects must remain completely unaffected by the English-only guard
  const Lookup ja_lookup(query, language::get("ja"));
  const auto ja_res = ja_lookup.lookup("食べた", 16, 32);
  EXPECT(std::ranges::any_of(ja_res, [](const LookupResult& r) {
           return r.term.expression == "食う" && r.matched == "食べた";
         }),
         "Japanese session redirect must remain unaffected by English redirect guard");
}

}  // namespace

int main() {
  test_english_preprocessor();
  test_irregular_and_blocking();
  test_stem_exclude_and_double_inflection();
  test_phrasal_interposed_and_placeholders();
  test_lookup_and_redirect_guard();

  if (g_failures > 0) {
    std::cerr << g_failures << " test(s) failed.\n";
    return EXIT_FAILURE;
  }
  std::cout << "All hoshidicts English native tests passed.\n";
  return EXIT_SUCCESS;
}
