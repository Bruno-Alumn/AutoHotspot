// SPDX-License-Identifier: GPL-3.0-only
package io.github.brunoalumn.autohotspot;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

import io.github.brunoalumn.autohotspot.OtpForwarder.OtpPayload;
import org.junit.Test;

public final class OtpForwarderTest {
    private static final long NOW = 1_790_000_000_000L;

    private static void assertCode(String expected, String body) {
        OtpPayload otp = OtpForwarder.extractOtp("Bank", body, NOW);
        assertNotNull(body, otp);
        assertEquals(body, expected, otp.code);
    }

    private static void assertNoCode(String body) {
        OtpPayload otp = OtpForwarder.extractOtp("Bank", body, NOW);
        assertNull(body + " -> " + (otp == null ? "" : otp.code), otp);
    }

    @Test
    public void readsSpanishCodes() {
        assertCode("912345", "Tu código de verificación es 912345");
        assertCode("883920", "clave de un solo uso 883920");
        assertCode("883920", "Su clave de un solo uso es: 883920. No la comparta con nadie.");
        assertCode("4821", "Introduce el PIN 4821 para continuar");
        assertCode("736251", "736251 es tu código de acceso a Bizum");
        assertCode("73625184", "CÓDIGO DE SEGURIDAD: 73625184");
        assertCode("550123", "Usa 550123 para iniciar sesión en tu cuenta");
        assertCode("912345", "Tu código para Amazon.es es 912345");
    }

    @Test
    public void readsEnglishCodes() {
        assertCode("7741", "OTP: 7741");
        assertCode("482910", "Your verification code is 482910. It expires in 10 minutes.");
        assertCode("482910", "Use 482910 to log in to your account");
        assertCode("55120", "Your passcode is 55120");
        assertCode("482910", "482910 is your Uber code. Never share it.");
        assertCode("482910", "Your Amazon security code.\n482910");
        assertCode("482910", "<#> Your login code: 482910\nabCdEfGh123");
    }

    @Test
    public void readsPrefixedCodes() {
        assertCode("482910", "G-482910 is your Google verification code");
        assertCode("482910", "Tu código de verificación de Google es G-482910");
        assertCode("48291", "FB-48291 is your Facebook confirmation code");
    }

    @Test
    public void joinsSpacedCodes() {
        assertCode("482910", "Código de seguridad: 482 910");
        assertCode("482910", "Your WhatsApp code: 482-910");
        assertCode("48291033", "Your code is 4829 1033");
        assertCode("482910", "Your code is 482\u00A0910");
    }

    @Test
    public void picksTheCodeAmongOtherNumbers() {
        assertCode("7741", "Compra de 1500 EUR con tarjeta 4821 el 21/12/2026. Código: 7741");
        assertCode("7741", "Código 7741 para autorizar un pago de 15,00 € en AMAZON");
        assertCode("482910", "Your code for order 55123 is 482910");
        assertCode("482910", "Card ending in 4821: your OTP is 482910. Not you? Call 900 123 456");
        assertCode("482910", "Your code is 482910. https://example.com/login/991122");
        assertCode("482910", "21 dic 2026: tu código es 482910");
    }

    @Test
    public void rejectsTextsWithoutCodeWords() {
        assertNoCode("Nos vemos a las 1430 en la oficina 482910");
        assertNoCode("Feliz 2026!");
        assertNoCode("Your parcel 482910 arrives today");
        assertNoCode("");
        assertNoCode(null);
    }

    @Test
    public void rejectsPrices() {
        assertNoCode("Tu PIN fue usado en una compra de 15,00 €");
        assertNoCode("Clave aceptada: 1500 €");
        assertNoCode("Your code saves you: $1500");
        assertNoCode("Código aceptado: 1.234,56 EUR");
    }

    @Test
    public void rejectsDatesAndYears() {
        assertNoCode("Cambia tu clave antes del 21/12/2026");
        assertNoCode("Tu PIN caduca en 2026");
        assertNoCode("New login on 21-12-2026 at 14:30");
        assertNoCode("2026 es un año clave para nosotros");
        // Unless the text plainly says so.
        assertCode("2026", "Tu código de verificación es 2026");
        assertCode("2026", "2026 is your Uber code");
    }

    @Test
    public void rejectsPhoneAndCardNumbers() {
        assertNoCode("Clave cambiada. Si no has sido tú llama al 912345678");
        assertNoCode("PIN bloqueado: 600 123 456");
        assertNoCode("New login. Not you? Call +34 912 34 56 78");
        assertNoCode("Password changed. Text STOP to 22123");
        assertNoCode("PIN activado, tarjeta: 4111 1111 1111 1111");
        assertNoCode("Tu PIN de la tarjeta terminada en 4821 ha sido cambiado");
    }

    @Test
    public void rejectsOrdersAndOtherKindsOfCode() {
        assertNoCode("Your order 482910 has shipped. Login to track it.");
        assertNoCode("Pedido nº 482910 confirmado. No compartas tu clave.");
        assertNoCode("Login to see ORD-482910");
        assertNoCode("Tu código postal es 28013");
        assertNoCode("Use promo code 48291 when you log in");
        assertNoCode("Tu código de descuento: 48291");
    }

    @Test
    public void rejectsCodesOfTheWrongLength() {
        assertNoCode("Your code is 123");
        assertNoCode("Your code is 123456789");
    }

    @Test
    public void keepsSenderAndTime() {
        OtpPayload otp = OtpForwarder.extractOtp(" Google\n", "OTP: 7741", NOW);
        assertEquals("Google", otp.sender);
        assertEquals(NOW, otp.timestampMs);
        assertEquals("", OtpForwarder.extractOtp(null, "OTP: 7741", NOW).sender);
    }

    @Test
    public void wireFormatRoundTrips() {
        OtpPayload sent = new OtpPayload("004829", "Caja \"Ñ\" {ES}", NOW - 5_000L);
        String line = OtpForwarder.formatOtpCommand(sent);
        assertTrue(line.startsWith("OTP:{"));
        assertFalse(line.contains("\n"));
        OtpPayload got = OtpForwarder.parseOtpCommand(line + "\n", NOW);
        assertEquals("004829", got.code);
        assertEquals(sent.sender, got.sender);
        assertEquals(sent.timestampMs, got.timestampMs);
    }

    @Test
    public void parseFallsBackToNowForBadTimes() {
        assertEquals(NOW, OtpForwarder.parseOtpCommand("OTP:{\"code\":\"7741\"}", NOW).timestampMs);
        assertEquals(NOW, OtpForwarder.parseOtpCommand(
                "OTP:{\"code\":\"7741\",\"ts\":" + (NOW + 60_000L) + "}", NOW).timestampMs);
    }

    @Test
    public void parseRejectsInvalidCommands() {
        for (String line : new String[] {null, "", "PING", "OTP:", "OTP:{", "OTP:{}",
                "OTP:{\"code\":null}", "OTP:{\"code\":\"12\"}", "OTP:{\"code\":\"123456789\"}",
                "OTP:{\"code\":\"http://x\"}"}) {
            assertNull(line, OtpForwarder.parseOtpCommand(line, NOW));
        }
        OtpPayload nullFrom = OtpForwarder.parseOtpCommand(
                "OTP:{\"code\":\"7741\",\"from\":null}", NOW);
        assertNotNull(nullFrom);
        assertEquals("", nullFrom.sender);
    }

    @Test
    public void formatRefusesInvalidPayloads() {
        assertEquals("", OtpForwarder.formatOtpCommand(null));
        assertEquals("", OtpForwarder.formatOtpCommand(new OtpPayload("", "Bank", NOW)));
    }

    @Test
    public void receiverOnlyDevicesNeverForwardOwnOtps() {
        FakeContext ctx = new FakeContext();
        OtpForwarder.setOtpForwardEnabled(ctx, true);
        HotspotPeerStore.setDeviceRole(ctx, HotspotPeerStore.ROLE_CLIENT);
        assertFalse(OtpForwarder.sharesFromThisPhone(ctx));

        HotspotPeerStore.setDeviceRole(ctx, HotspotPeerStore.ROLE_HOST);
        assertTrue(OtpForwarder.sharesFromThisPhone(ctx));

        HotspotPeerStore.setDeviceRole(ctx, HotspotPeerStore.ROLE_BOTH);
        assertTrue(OtpForwarder.sharesFromThisPhone(ctx));

        OtpForwarder.setOtpForwardEnabled(ctx, false);
        assertFalse(OtpForwarder.sharesFromThisPhone(ctx));
    }
}
