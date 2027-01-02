package com.example.siteops.conversation;

import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.regex.Pattern;

/**
 * Reads the fixed command words people type. No guessing: a message either
 * starts with a known word or it is not a command.
 */
final class CommandParser {

    enum Verb {
        LIST_MINE, HELP, ASSIGN, ACCEPT, DECLINE, HAND_UP, ASK_SUPPORT, DONE, APPROVE, SEND_BACK,
        TAKE_OVER, GIVE_TIME, REASSIGN, CANCEL, PICTURES, ATTACH, LINKED,
        MENU, LIST_PEOPLE, ADD_PERSON, LIST_GIVEN,
        OPEN_NCR, OPEN_OBSERVATION, LIST_NCR, LIST_OBSERVATIONS,
        NEW_REQUEST, LIST_REQUESTS, ASSIGN_REQUEST, DISMISS_REQUEST, NONE
    }

    /**
     * @param refNo the task number when the person wrote one, else null
     * @param rest  what follows the command word and number, as typed
     */
    record Parsed(Verb verb, Long refNo, String rest) {
    }

    private static final Locale TURKISH = Locale.forLanguageTag("tr");

    private static final Set<String> LIST_MINE =
            Set.of("islerim", "isler", "bekleyen islerim", "bekleyen isler", "acik islerim");
    /** The written list of commands, for people who would rather type them. */
    private static final Set<String> HELP = Set.of("komutlar", "komut listesi");
    /** What can be done right now, one message each, answered by replying. */
    private static final Set<String> MENU = Set.of("yardim", "menu", "secenekler", "ne yapabilirim");
    private static final Set<String> LIST_PEOPLE = Set.of("kisiler", "kisi listesi", "rehber");
    private static final Set<String> LIST_NCR = Set.of("ncrlar", "ncr lar", "ncr listesi", "acik ncrlar",
            "acik ncr lar", "uygunsuzluklar", "acik uygunsuzluklar");
    private static final Set<String> LIST_OBSERVATIONS = Set.of("gozlemler", "gozlem listesi", "acik gozlemler",
            "observationlar", "observation listesi");
    private static final Set<String> LIST_GIVEN = Set.of("verdiklerim", "verdigim isler", "verdigim isleri goster",
            "atadiklarim", "atadigim isler");
    private static final Set<String> LIST_REQUESTS =
            Set.of("talepler", "acik talepler", "bekleyen talepler", "talep listesi");
    /** Marks an offer that is taken up by saying yes, whatever else the reply might have added. */
    static final String YES_ONLY = "{-}";
    private static final Set<String> AGREES = Set.of("evet", "tamam", "olur", "ilet", "gonder", "ok", "okey",
            "evet ilet", "evet gonder", "kaydet", "kabul",
            "evet evet", "evet lutfen", "evet dogru", "evet tamam", "tamam evet", "evet yap", "yap",
            "dogru", "aynen", "aynen oyle", "he", "oki", "tamamdir", "olur yap", "tamam yap");
    /** A thumbs-up or an OK hand, with or without a skin tone, and nothing else. */
    private static final Pattern YES_SIGN =
            Pattern.compile("(?:[\\x{1F44D}\\x{1F44C}][\\x{1F3FB}-\\x{1F3FF}]?\\s*)+");

    /** Small talk the line answers in kind instead of treating it as a command it failed to read. */
    enum Courtesy { THANKS, GREETING }

    private static final Set<String> THANKS = Set.of("tesekkur", "tesekkurler", "tesekkur ederim",
            "tesekkur ederiz", "cok tesekkur", "cok tesekkurler", "cok tesekkur ederim", "tesekkurler kolay gelsin",
            "tamam tesekkurler", "tamam tesekkur ederim", "sagol", "sag ol", "sagolun", "sag olun", "cok sagol",
            "eyvallah", "eline saglik", "elinize saglik", "tsk", "tskler");
    private static final Set<String> GREETINGS = Set.of("merhaba", "merhabalar", "selam", "selamlar", "slm", "mrb",
            "gunaydin", "iyi gunler", "iyi aksamlar", "iyi calismalar", "kolay gelsin", "hayirli isler",
            "hayirli sabahlar", "gunaydin kolay gelsin", "merhaba kolay gelsin", "selam kolay gelsin",
            "selamun aleykum");

    /** Command words after folding; two-word commands are listed with the space. */
    private static final Map<String, Verb> WORDS = Map.ofEntries(
            Map.entry("is ver", Verb.ASSIGN), Map.entry("isver", Verb.ASSIGN),
            Map.entry("gorev ver", Verb.ASSIGN), Map.entry("ata", Verb.ASSIGN),
            Map.entry("kabul", Verb.ACCEPT), Map.entry("aliyorum", Verb.ACCEPT),
            Map.entry("ret", Verb.DECLINE), Map.entry("red", Verb.DECLINE), Map.entry("reddet", Verb.DECLINE),
            Map.entry("devret", Verb.HAND_UP),
            Map.entry("destek", Verb.ASK_SUPPORT), Map.entry("destek iste", Verb.ASK_SUPPORT),
            Map.entry("yaptim", Verb.DONE), Map.entry("tamamladim", Verb.DONE),
            Map.entry("bitti", Verb.DONE), Map.entry("bitirdim", Verb.DONE), Map.entry("tamamlandi", Verb.DONE),
            Map.entry("onay", Verb.APPROVE), Map.entry("onayla", Verb.APPROVE),
            Map.entry("onayliyorum", Verb.APPROVE), Map.entry("uygun", Verb.APPROVE),
            Map.entry("iade", Verb.SEND_BACK),
            Map.entry("ustlen", Verb.TAKE_OVER), Map.entry("ustleniyorum", Verb.TAKE_OVER),
            Map.entry("sure", Verb.GIVE_TIME), Map.entry("ek sure", Verb.GIVE_TIME),
            Map.entry("aktar", Verb.REASSIGN),
            Map.entry("iptal", Verb.CANCEL),
            Map.entry("kisi ekle", Verb.ADD_PERSON), Map.entry("kisi kaydet", Verb.ADD_PERSON),
            Map.entry("talep", Verb.NEW_REQUEST), Map.entry("talep ac", Verb.NEW_REQUEST),
            Map.entry("talep bildir", Verb.NEW_REQUEST), Map.entry("istek", Verb.NEW_REQUEST),
            Map.entry("talep ata", Verb.ASSIGN_REQUEST), Map.entry("talep ver", Verb.ASSIGN_REQUEST),
            Map.entry("talep kapat", Verb.DISMISS_REQUEST),
            Map.entry("foto", Verb.PICTURES), Map.entry("fotograf", Verb.PICTURES),
            Map.entry("fotograflar", Verb.PICTURES), Map.entry("resim", Verb.PICTURES),
            Map.entry("resimler", Verb.PICTURES),
            // Two words on purpose: a sentence seldom begins with both.
            Map.entry("foto ekle", Verb.ATTACH), Map.entry("fotograf ekle", Verb.ATTACH),
            Map.entry("resim ekle", Verb.ATTACH), Map.entry("foto koy", Verb.ATTACH),
            Map.entry("fotograf koy", Verb.ATTACH), Map.entry("ek foto", Verb.ATTACH),
            Map.entry("ek fotograf", Verb.ATTACH), Map.entry("aciklama foto", Verb.ATTACH),
            Map.entry("aciklama fotografi", Verb.ATTACH),
            Map.entry("bagli is", Verb.LINKED), Map.entry("alt is", Verb.LINKED),
            Map.entry("bagli gorev", Verb.LINKED),
            Map.entry("ncr", Verb.OPEN_NCR), Map.entry("ncr ac", Verb.OPEN_NCR),
            Map.entry("uygunsuzluk", Verb.OPEN_NCR), Map.entry("uygunsuzluk ac", Verb.OPEN_NCR),
            Map.entry("gozlem", Verb.OPEN_OBSERVATION), Map.entry("gozlem ac", Verb.OPEN_OBSERVATION),
            Map.entry("observation", Verb.OPEN_OBSERVATION), Map.entry("observation ac", Verb.OPEN_OBSERVATION));

    private CommandParser() {
    }

    static Parsed parse(String body) {
        if (body == null || body.isBlank()) {
            return new Parsed(Verb.NONE, null, "");
        }
        String whole = fold(body);
        if (LIST_MINE.contains(whole)) {
            return new Parsed(Verb.LIST_MINE, null, "");
        }
        if (HELP.contains(whole)) {
            return new Parsed(Verb.HELP, null, "");
        }
        if (MENU.contains(whole)) {
            return new Parsed(Verb.MENU, null, "");
        }
        if (LIST_PEOPLE.contains(whole)) {
            return new Parsed(Verb.LIST_PEOPLE, null, "");
        }
        if (LIST_REQUESTS.contains(whole)) {
            return new Parsed(Verb.LIST_REQUESTS, null, "");
        }
        if (LIST_GIVEN.contains(whole)) {
            return new Parsed(Verb.LIST_GIVEN, null, "");
        }
        if (LIST_NCR.contains(whole)) {
            return new Parsed(Verb.LIST_NCR, null, "");
        }
        if (LIST_OBSERVATIONS.contains(whole)) {
            return new Parsed(Verb.LIST_OBSERVATIONS, null, "");
        }
        String[] words = body.strip().split("\\s+");
        String first = fold(words[0]);
        int used = 1;
        Verb verb = null;
        if (words.length > 1) {
            verb = WORDS.get(first + " " + fold(words[1]));
            if (verb != null) {
                used = 2;
            }
        }
        if (verb == null) {
            verb = WORDS.get(first);
        }
        if (verb == null) {
            return new Parsed(Verb.NONE, null, body.strip());
        }
        Long refNo = null;
        // A bare number right after the command is the task number — unless it
        // counts days or weeks ("kabul 3 gün").
        if (verb != Verb.ASSIGN && verb != Verb.ADD_PERSON && verb != Verb.NEW_REQUEST
                && verb != Verb.OPEN_NCR && verb != Verb.OPEN_OBSERVATION
                && words.length > used && !isCount(words, used)) {
            refNo = refNo(words[used]);
            if (refNo != null) {
                used++;
            }
        }
        String rest = restAfter(body.strip(), used);
        if ((verb == Verb.PICTURES || verb == Verb.ATTACH) && refNo == null && !rest.isEmpty()) {
            // "foto" takes a task number and nothing else, "foto ekle" a number
            // and then a few words: a sentence that merely begins with the word
            // ("Fotoğraf eklemeyi …") is not that command.
            return new Parsed(Verb.NONE, null, body.strip());
        }
        if ((verb == Verb.LINKED || verb == Verb.OPEN_NCR || verb == Verb.OPEN_OBSERVATION)
                && !rest.isEmpty() && !rest.contains(":")) {
            // "bağlı iş 12 Ad Soyad: tanım", "ncr Ad Soyad: tanım" — without the
            // colon it is talk about such things ("bağlı iş gibi düşünebiliriz",
            // "NCR açmak istiyorum"), not the command.
            return new Parsed(Verb.NONE, null, body.strip());
        }
        return new Parsed(verb, refNo, rest);
    }

    /**
     * Reads an answer given by replying to a message that offered or asked
     * for something: the answer is the rest of the command that message
     * started. A command that needs nothing more runs whatever the reply says.
     * {@code {}} in the prefix marks where the answer goes when it does not
     * go at the end.
     */
    static Parsed parseUnder(String prefix, String body) {
        String answer = body == null ? "" : body.strip();
        if (prefix.endsWith(YES_ONLY)) {
            return agrees(answer)
                    ? parse(prefix.substring(0, prefix.length() - YES_ONLY.length()).strip())
                    : new Parsed(Verb.NONE, null, answer);
        }
        Parsed alone = parse(prefix);
        if (alone.verb() == Verb.LIST_MINE || alone.verb() == Verb.MENU || alone.verb() == Verb.HELP
                || alone.verb() == Verb.LIST_PEOPLE || alone.verb() == Verb.LIST_REQUESTS
                || alone.verb() == Verb.LIST_GIVEN || alone.verb() == Verb.LIST_NCR
                || alone.verb() == Verb.LIST_OBSERVATIONS) {
            return alone;
        }
        return parse(prefix.contains("{}") ? prefix.replace("{}", answer) : prefix + " " + answer);
    }

    private static final Set<String> DECLINES = Set.of("hayir", "yok", "vazgec", "vazgectim", "istemiyorum",
            "olmaz", "bosver", "gerek yok", "yanlislikla", "yanlis");

    /**
     * Whether an answer simply says yes. A yes typed in a hurry ("Evett",
     * "evet.", a thumbs-up) is still a yes; a sentence that only contains the
     * word is not.
     */
    static boolean agrees(String body) {
        if (body == null) {
            return false;
        }
        String folded = fold(body);
        if (folded.isEmpty()) {
            return YES_SIGN.matcher(body.strip()).matches();
        }
        return AGREES.contains(folded) || AGREES.contains(folded.replaceAll("([a-z])\\1+", "$1"));
    }

    /** Thanks or a greeting and nothing else. */
    static java.util.Optional<Courtesy> courtesy(String body) {
        String folded = fold(body);
        return THANKS.contains(folded) ? java.util.Optional.of(Courtesy.THANKS)
                : GREETINGS.contains(folded) ? java.util.Optional.of(Courtesy.GREETING)
                : java.util.Optional.empty();
    }

    /** Whether an answer turns down what was offered instead of taking it up. */
    static boolean declines(String body) {
        return body != null && DECLINES.contains(fold(body).replaceAll("[.!,]+$", "").strip());
    }

    private static boolean isCount(String[] words, int at) {
        if (words.length <= at + 1 || !words[at].matches("[0-9]{1,3}")) {
            return false;
        }
        String unit = fold(words[at + 1]);
        return unit.equals("gun") || unit.equals("hafta");
    }

    private static Long refNo(String word) {
        // "#12" for a task, "T12" for a request; the command says which is meant.
        String digits = word.matches("(?:#|[tT])[0-9]+") ? word.substring(1) : word;
        if (!digits.matches("[0-9]{1,9}")) {
            return null;
        }
        return Long.parseLong(digits);
    }

    /** The message with its first {@code words} words removed, spacing inside the rest kept. */
    private static String restAfter(String text, int words) {
        int at = 0;
        for (int i = 0; i < words; i++) {
            while (at < text.length() && !Character.isWhitespace(text.charAt(at))) {
                at++;
            }
            while (at < text.length() && Character.isWhitespace(text.charAt(at))) {
                at++;
            }
        }
        return text.substring(at).strip();
    }

    /**
     * Lower-cases the Turkish way and drops the letters people type either
     * way on a phone keyboard, so "İşlerim", "ISLERIM" and "islerim?" are the
     * same word.
     */
    static String fold(String raw) {
        if (raw == null) {
            return "";
        }
        String lower = raw.toLowerCase(TURKISH)
                .replace('ı', 'i').replace('ş', 's').replace('ğ', 'g')
                .replace('ü', 'u').replace('ö', 'o').replace('ç', 'c');
        return lower.replaceAll("[^a-z0-9 ]", " ").replaceAll("\\s+", " ").strip();
    }
}
