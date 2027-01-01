package com.example.siteops.conversation;

import com.example.siteops.domain.ReasonCode;
import com.example.siteops.domain.TaskRuleViolation;
import java.util.List;

/** The wording people read. One place, so a phrase is changed once. */
final class Texts {

    private Texts() {
    }

    static String reason(ReasonCode code) {
        return switch (code) {
            case NO_TIME -> "Yetiştiremiyorum";
            case NO_AUTHORITY -> "Yetkim yok";
            case NO_MATERIAL_OR_EQUIPMENT -> "Malzeme / ekipman yok";
            case MISSING_INFORMATION -> "Bilgi / proje eksik";
            case NOT_MY_SCOPE -> "Benim işim değil";
            case NEEDS_SUPPORT -> "Destek gerekiyor";
            case WORK_INCOMPLETE -> "İş eksik";
            case QUALITY_NOT_ACCEPTABLE -> "Kalite uygun değil";
            case EVIDENCE_INSUFFICIENT -> "Fotoğraf yetersiz";
            case WRONG_LOCATION -> "Yanlış yer";
            case NO_LONGER_NEEDED -> "Gerek kalmadı";
            case DUPLICATE -> "Aynı iş iki kez açılmış";
            case OPENED_BY_MISTAKE -> "Yanlışlıkla açıldı";
        };
    }

    /** The reasons that fit a situation, in the order they are numbered for the person. */
    static List<ReasonCode> reasons(ReasonCode.Use use) {
        return ReasonCode.forUse(use).stream().sorted().toList();
    }

    static String refusal(TaskRuleViolation.Code code) {
        return switch (code) {
            case WRONG_STATUS -> "Bu iş şu an bu işleme uygun durumda değil.";
            case NOT_ALLOWED -> "Bu işlemi bu işte siz yapamazsınız.";
            case DUE_DATE_REQUIRED -> "Termin tarihi gerekli.";
            case DUE_DATE_IN_PAST -> "Termin geçmiş bir tarih olamaz.";
            case DUE_DATE_NOT_LATER -> "Ek süre için yeni tarih, mevcut terminden sonra olmalı.";
            case EVIDENCE_REQUIRED -> "Tamamlandı bildirimi için en az bir fotoğraf gerekli.";
            case REASON_REQUIRED, REASON_NOT_APPLICABLE -> "Listeden bir neden seçin.";
            case TARGET_REQUIRED -> "Kime verileceği belirtilmeli.";
            case TARGET_SAME_PERSON -> "İş zaten o kişide.";
            case NO_SUPERIOR -> "Sistemde üst amiriniz tanımlı değil; işi devredemiyorum.";
        };
    }
}
