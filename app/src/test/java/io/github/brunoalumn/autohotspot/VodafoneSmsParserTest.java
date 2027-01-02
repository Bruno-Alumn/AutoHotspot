// SPDX-License-Identifier: GPL-3.0-only
package io.github.brunoalumn.autohotspot;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import io.github.brunoalumn.autohotspot.VodafoneSmsParser.EventType;
import io.github.brunoalumn.autohotspot.VodafoneSmsParser.ParsedSms;
import org.junit.Test;

public final class VodafoneSmsParserTest {
    private static ParsedSms parse(String body) {
        return VodafoneSmsParser.parse("Vodafone", body);
    }

    private static void assertRenewed(String body, double gb, int days) {
        ParsedSms p = parse(body);
        assertEquals(body, EventType.RENEWED, p.type);
        assertEquals(body, gb, p.gbValue, 0.0001);
        assertEquals(body, days, p.cycleDays);
    }

    private static void assertRemaining(String body, double gb) {
        ParsedSms p = parse(body);
        assertEquals(body, EventType.REMAINING_GB, p.type);
        assertEquals(body, gb, p.gbValue, 0.0001);
    }

    private static void assertPercent(String body, int percent) {
        ParsedSms p = parse(body);
        assertEquals(body, EventType.PERCENT_USED, p.type);
        assertEquals(body, percent, p.percentUsed);
    }

    private static void assertIgnored(String body) {
        assertEquals(body, EventType.NONE, parse(body).type);
    }

    @Test
    public void recognizesVodafoneSenders() {
        for (String s : new String[] {"Vodafone", "VODAFONE", "vodafone", "Vodafone ES",
                "INFOVODAFONE", "22123", "22134", "134", "+3422123"}) {
            assertTrue(s, VodafoneSmsParser.isVodafoneSender(s));
        }
        for (String s : new String[] {null, "", "Movistar", "+34600123134", "1340", "221234",
                "NotVodafone"}) {
            assertFalse(String.valueOf(s), VodafoneSmsParser.isVodafoneSender(s));
        }
    }

    @Test
    public void ignoresOtherSendersAndEmptyBodies() {
        assertEquals(EventType.NONE,
                VodafoneSmsParser.parse("+34600111222", "Te quedan 12,5 GB").type);
        assertEquals(EventType.NONE, VodafoneSmsParser.parse(null, "Te quedan 12,5 GB").type);
        assertEquals(EventType.NONE, VodafoneSmsParser.parse("Vodafone", null).type);
        assertIgnored("");
        assertIgnored("Tu factura ya está disponible en Mi Vodafone.");
    }

    @Test
    public void spanishRenewals() {
        assertRenewed("Vodafone: Hemos renovado tu tarifa. Disfruta de 150 GB durante 28 días.",
                150.0, 28);
        assertRenewed("Tu tarifa Prepago se ha renovado con 50GB para los próximos 30 días", 50.0, 30);
        assertRenewed("Hoy se renueva tu cuota. ¡Gracias!", Double.NaN, 28);
        assertRenewed("Se ha renovado tu tarifa. En el ciclo anterior consumiste 43 GB.",
                Double.NaN, 28);
        assertRenewed("Se ha renovado tu tarifa: 10 GB extra + 150 GB", 150.0, 28);
    }

    @Test
    public void renewalsThatDidNotHappenAreIgnored() {
        assertIgnored("No se ha renovado tu tarifa por falta de saldo.");
        assertIgnored("Tu tarifa prepago no se ha renovado. Recarga 20 euros.");
        assertIgnored("Recarga ahora y renueva tu cuota con 150 GB");
        assertIgnored("Mañana se renueva tu cuota de 150 GB");
        assertIgnored("Cuando se haya renovado tu tarifa tendrás 150 GB");
    }

    @Test
    public void spanishRemainingData() {
        assertRemaining("Te quedan 12,5 GB hasta el 12/05.", 12.5);
        assertRemaining("Dispones de 45.2 GB. Consulta en Mi Vodafone.", 45.2);
        assertRemaining("Te quedan aún 3GB de 50GB", 3.0);
        assertRemaining("Te quedan 0 GB", 0.0);
        assertRemaining("Has consumido el 80% de tus gigas. Te quedan 29,7 GB.", 29.7);
    }

    @Test
    public void convertsMegabytes() {
        assertRemaining("Te quedan 500 MB", 500.0 / 1024.0);
        assertRemaining("Te quedan 1.024 MB", 1.0);
        assertRemaining("Te quedan 1.536,0 MB", 1.5);
        assertRemaining("Te quedan 512,5MB", 512.5 / 1024.0);
    }

    @Test
    public void percentageAlerts() {
        assertPercent("Has consumido el 80% de tus gigas.", 80);
        assertPercent("Has alcanzado el 100% de los datos de tu tarifa", 100);
        assertPercent("Has consumido el 80 % de tus 150GB", 80);
        assertIgnored("Has consumido el 80% de tus minutos.");
        assertIgnored("Cuando hayas consumido el 100% de tus datos, navegarás a menor velocidad.");
    }

    @Test
    public void englishMessages() {
        assertRenewed("Your plan has been renewed: 150 GB for 28 days", 150.0, 28);
        assertRemaining("Data remaining: 18.4 GB", 18.4);
        assertRemaining("You have 7.5 GB of data left", 7.5);
        assertPercent("You have used 80% of your data", 80);
        assertIgnored("You have used 5 GB");
        assertIgnored("Your plan has not been renewed");
    }

    @Test
    public void otherAllowancesDoNotOverwriteThePlan() {
        assertIgnored("Bienvenido a Francia. Dispones de 23 GB en roaming en la UE.");
        assertIgnored("Dispones de 10 GB extra gratis este fin de semana.");
        assertIgnored("Te quedan 5 días para usar tus 20 GB");
    }

    @Test
    public void ignoresPastTenseDaysAndTracksWhetherCycleDaysWereExplicit() {
        ParsedSms withPast = parse(
                "Hace 2 días recargaste saldo. Se ha renovado tu tarifa con 150 GB durante 28 días.");
        assertEquals(EventType.RENEWED, withPast.type);
        assertEquals(150.0, withPast.gbValue, 0.0001);
        assertEquals(28, withPast.cycleDays);
        assertTrue(withPast.hasCycleDays);

        ParsedSms implicit = parse("Hoy se renueva tu cuota. ¡Gracias!");
        assertEquals(EventType.RENEWED, implicit.type);
        assertEquals(28, implicit.cycleDays);
        assertFalse(implicit.hasCycleDays);
    }
}
