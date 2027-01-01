package com.example.siteops.conversation;

import static org.assertj.core.api.Assertions.assertThat;

import com.example.siteops.conversation.CommandParser.Parsed;
import com.example.siteops.conversation.CommandParser.Verb;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;

class CommandParserTest {

    @ParameterizedTest
    @CsvSource(delimiter = '|', nullValues = "-", value = {
            "işlerim                          | LIST_MINE | -  | ''",
            "Yardım                           | MENU      | -  | ''",
            "menü                             | MENU      | -  | ''",
            "Komutlar                         | HELP      | -  | ''",
            "Kişiler                          | LIST_PEOPLE | - | ''",
            "Talepler                         | LIST_REQUESTS | - | ''",
            "talep 3 numaralı vinç arızalı     | NEW_REQUEST | - | 3 numaralı vinç arızalı",
            "Talep ata T7 Ali Veli, yarın      | ASSIGN_REQUEST | 7 | Ali Veli, yarın",
            "talep ata Ali Veli                | ASSIGN_REQUEST | - | Ali Veli",
            "talep kapat 7                     | DISMISS_REQUEST | 7 | ''",
            "kişi ekle Ali Veli, 0532 123 45 67 | ADD_PERSON | - | Ali Veli, 0532 123 45 67",
            "Kişi ekle 12 Eylül Usta, 05321234567 | ADD_PERSON | - | 12 Eylül Usta, 05321234567",
            "kabul 12 yarın                   | ACCEPT    | 12 | yarın",
            "KABUL #12 15.01                  | ACCEPT    | 12 | 15.01",
            "kabul yarın                      | ACCEPT    | -  | yarın",
            "kabul 15.01                      | ACCEPT    | -  | 15.01",
            "kabul 3 gün                      | ACCEPT    | -  | 3 gün",
            "kabul 12 3 gün                   | ACCEPT    | 12 | 3 gün",
            "kabul 12                         | ACCEPT    | 12 | ''",
            "ret 12 2                         | DECLINE   | 12 | 2",
            "Reddet 7                         | DECLINE   | 7  | ''",
            "devret 12 1                      | HAND_UP   | 12 | 1",
            "devret 12 Zeynep Aksoy 2         | HAND_UP   | 12 | Zeynep Aksoy 2",
            "destek 12 Zeynep Aksoy           | ASK_SUPPORT | 12 | Zeynep Aksoy",
            "Destek iste 12 Zeynep            | ASK_SUPPORT | 12 | Zeynep",
            "destek Zeynep Aksoy              | ASK_SUPPORT | -  | Zeynep Aksoy",
            "Yaptım 12                        | DONE      | 12 | ''",
            "TAMAMLADIM                       | DONE      | -  | ''",
            "onay                             | APPROVE   | -  | ''",
            "Onaylıyorum 4                    | APPROVE   | 4  | ''",
            "iade 4 3                         | SEND_BACK | 4  | 3",
            "üstlen 9 cuma                    | TAKE_OVER | 9  | cuma",
            "süre 9 20.01                     | GIVE_TIME | 9  | 20.01",
            "ek süre 9 20.01                  | GIVE_TIME | 9  | 20.01",
            "aktar 9 Zeynep Aksoy             | REASSIGN  | 9  | Zeynep Aksoy",
            "iptal 9 1                        | CANCEL    | 9  | 1",
            "foto 12                          | PICTURES  | 12 | ''",
            "Fotoğraflar #12                  | PICTURES  | 12 | ''",
            "resim                            | PICTURES  | -  | ''",
            "iş ver Murat Kaya: 3. kat kalıbı | ASSIGN    | -  | Murat Kaya: 3. kat kalıbı",
            "İŞ VER Murat: 12 adet kolon      | ASSIGN    | -  | Murat: 12 adet kolon",
            "ata 12 numara: kalıp             | ASSIGN    | -  | 12 numara: kalıp",
    })
    void whatIsTypedBecomesACommand(String typed, Verb verb, Long refNo, String rest) {
        assertThat(CommandParser.parse(typed)).isEqualTo(new Parsed(verb, refNo, rest));
    }

    @ParameterizedTest
    @ValueSource(strings = {"merhaba, nasılsınız", "işlerim neler", "onaylar mısınız", "yarın kabul", "12",
            "kabuledildi", "#12 kabul"})
    void ordinaryTalkIsNotACommand(String typed) {
        assertThat(CommandParser.parse(typed).verb()).isEqualTo(Verb.NONE);
    }

    @ParameterizedTest
    @CsvSource(delimiter = '|', nullValues = "-", value = {
            // what our message started      | the reply      | what it means
            "kabul 12                        | yarın          | ACCEPT    | 12 | yarın",
            "kabul {} yarın                  | 12             | ACCEPT    | 12 | yarın",
            "kabul                           | 12 cuma        | ACCEPT    | 12 | cuma",
            "ret 12                          | 2              | DECLINE   | 12 | 2",
            "devret 12 Zeynep Aksoy          | 2              | HAND_UP   | 12 | Zeynep Aksoy 2",
            "iş ver                          | Murat Kaya: kalıp | ASSIGN | -  | Murat Kaya: kalıp",
            "yaptım 12                       | -              | DONE      | 12 | ''",
            "işlerim                         | ne yazsam olur | LIST_MINE | -  | ''",
            "kişiler                         | göster         | LIST_PEOPLE | - | ''",
            "talep ata 7                     | Ali Veli, yarın | ASSIGN_REQUEST | 7 | Ali Veli, yarın",
            "talep ata {} Ali Veli           | 7              | ASSIGN_REQUEST | 7 | Ali Veli",
            "talep ata                       | 7 Ali Veli, cuma | ASSIGN_REQUEST | 7 | Ali Veli, cuma",
            "talep asansör bozuk {-}         | Evet           | NEW_REQUEST | - | asansör bozuk",
            "talep asansör bozuk {-}         | bilmem         | NONE      | -  | bilmem",
    })
    void aReplyCompletesWhatTheQuotedMessageStarted(String prefix, String reply, Verb verb, Long refNo,
            String rest) {
        assertThat(CommandParser.parseUnder(prefix, reply)).isEqualTo(new Parsed(verb, refNo, rest));
    }

    @Test
    void nothingTypedIsNothing() {
        assertThat(CommandParser.parse(null).verb()).isEqualTo(Verb.NONE);
        assertThat(CommandParser.parse("   ").verb()).isEqualTo(Verb.NONE);
    }
}
