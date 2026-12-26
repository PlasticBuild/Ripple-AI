package com.plasticbuild.ripple;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.Test;
import static org.junit.Assert.*;

public class LocalTranslationTextTest {
    @Test public void plainSentenceAndOrdinaryNumbersStayTogether() throws Exception {
        for (String text : Arrays.asList("Hay 2 peras y 12 uvas.", "2026年12月26日", "Une boîte de 500 g",
                "Το κόστος είναι 25 ευρώ", "乗り場は１２番です", "O modelo é XYZ", "La cantidad es 47.90 euros")) {
            LocalTranslationText plan = new LocalTranslationText(text);
            assertEquals(text, plan.detectionText());
            assertEquals("answer", plan.translated(part -> { assertEquals(text, part); return "answer"; }));
        }
    }

    @Test public void keepsTableLinksTrackingAndBlankLinesWithoutTranslatingLiterals() throws Exception {
        String original = "  Pedido\tXZ-735492\r\n\r\nEnvío 9405 1234 5678 9012 3456 79\n"
            + "  Contacto\torders+es@example.org\nVisite https://example.org/a?q=Dos&v=3\nPedido\t00012  ";
        LocalTranslationText plan = new LocalTranslationText(original);
        assertEquals("Pedido Envío Contacto Visite Pedido", plan.detectionText());
        List<String> calls = new ArrayList<>();
        String actual = plan.translated(part -> { calls.add(part); return part.toUpperCase(Locale.ROOT); });
        assertEquals("  PEDIDO\tXZ-735492\r\n\r\nENVÍO 9405 1234 5678 9012 3456 79\n"
            + "  CONTACTO\torders+es@example.org\nVISITE https://example.org/a?q=Dos&v=3\nPEDIDO\t00012  ", actual);
        assertEquals(Arrays.asList("Pedido","Envío","Contacto","Visite"), calls);
    }

    @Test public void keepsCodesImmediatelyAfterLabelPunctuationAndNeverStripsTheUrlScheme() throws Exception {
        String source = "Envío:1234 5678 9012 3456 7890 12\nCorreo:Test12@example.org\n"
            + "網址：https://example.org/Home?q=Az\nCódigo:AZ-12345";
        LocalTranslationText plan = new LocalTranslationText(source);
        assertEquals("Envío: Correo: 網址： Código:", plan.detectionText());
        assertEquals("ENVÍO:1234 5678 9012 3456 7890 12\nCORREO:Test12@example.org\n"
            + "網址：https://example.org/Home?q=Az\nCÓDIGO:AZ-12345", plan.translated(part -> part.toUpperCase(Locale.ROOT)));
    }

    @Test public void nonLanguageSelectionNeverCallsTranslator() throws Exception {
        for (String text : Arrays.asList("📦 12345 67890 22222", "0102\u00a00304\u202f0000\u00a000",
                "078901", "١٢٣٤٥٦٧٨٩", "1Z999AA10123456784", "https://example.org/Fr?a=1", "a+b@example.org",
                "AZ-9900/ABC", "123.00\t$99.56", "www.example.org", "☎ +1 212 555 1234")) {
            LocalTranslationText plan = new LocalTranslationText(text);
            assertTrue(text, plan.literalRow());
            assertFalse(plan.hasWords());
            assertEquals("", plan.detectionText());
            assertEquals(text, plan.translated(part -> { throw new AssertionError("Unexpected translation"); }));
        }
        assertFalse(new LocalTranslationText("…").literalRow());
    }

    @Test public void emptyOrInterruptedPartsCannotPublishPartialResults() throws Exception {
        LocalTranslationText plan = new LocalTranslationText("Hola\nAdiós\nGracias");
        AtomicInteger calls = new AtomicInteger();
        assertThrows(ExecutionException.class, () -> plan.translated(text ->
            calls.incrementAndGet() == 2 ? "  " : "hello"));
        assertEquals(2, calls.get());
        assertThrows(InterruptedException.class, () -> plan.translated(text -> { throw new InterruptedException(); }));
    }

    @Test public void preservesTheUnicodeOuterSpacesAndNeverBreaksAnEmojiSequence() throws Exception {
        String original = "\u00a0café 👨‍👩‍👧‍👦\u202f\t42\n  prêt  ";
        assertEquals("\u00a0CAFÉ 👨‍👩‍👧‍👦\u202f\t42\n  PRÊT  ",
            new LocalTranslationText(original).translated(text -> text.toUpperCase(Locale.ROOT)));
    }
}
