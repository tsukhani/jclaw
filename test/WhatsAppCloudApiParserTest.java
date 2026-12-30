import channels.WhatsAppCloudApiParser;
import channels.WhatsAppDeliveryStatus;
import channels.WhatsAppInboundMessage;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import org.junit.jupiter.api.Test;
import play.test.UnitTest;

import java.time.Instant;
import java.util.Arrays;
import java.util.List;

/**
 * Unit coverage for {@link WhatsAppCloudApiParser} (JCLAW-446) — pure data
 * translation of the Cloud-API webhook JSON into a {@link WhatsAppInboundMessage}.
 * No HTTP, no DB; every test feeds a representative {@code entry[].changes[].value}
 * payload and asserts the normalized record. The Cloud-API invariants
 * ({@code chatType == direct}, {@code botMentioned == true}, {@code chatId == from})
 * are asserted alongside the per-type mapping.
 */
class WhatsAppCloudApiParserTest extends UnitTest {

    private static JsonObject json(String s) {
        return JsonParser.parseString(s).getAsJsonObject();
    }

    /** The one message {@code payload} carries, or null when it carries none. */
    private static WhatsAppInboundMessage parseOnly(JsonObject payload) {
        var all = WhatsAppCloudApiParser.parse(payload);
        assertTrue(all.size() <= 1, () -> "expected at most one message: " + all);
        return all.isEmpty() ? null : all.getFirst().message();
    }

    /** Wrap a single message object in the full entry/changes/value envelope. */
    private static JsonObject envelope(String messageJson) {
        return json("""
                {"object":"whatsapp_business_account","entry":[{"id":"WABA","changes":[{"field":"messages","value":{
                  "messaging_product":"whatsapp",
                  "metadata":{"display_phone_number":"15550100","phone_number_id":"PNID-1"},
                  "contacts":[{"profile":{"name":"Ada Lovelace"},"wa_id":"447900000001"}],
                  "messages":[%s]
                }}]}]}
                """.formatted(messageJson));
    }

    @Test
    void parsesTextMessageWithCloudApiInvariants() {
        var msg = parseOnly(envelope("""
                {"from":"447900000001","id":"wamid.TEXT","timestamp":"1","type":"text","text":{"body":"hello there"}}
                """));
        assertNotNull(msg);
        assertEquals(WhatsAppInboundMessage.MessageType.TEXT, msg.type());
        assertEquals("hello there", msg.text());
        assertEquals("wamid.TEXT", msg.messageId());
        assertEquals("447900000001", msg.from());
        assertEquals("447900000001", msg.chatId(), "1:1 chatId equals from");
        assertEquals(WhatsAppInboundMessage.CHAT_DIRECT, msg.chatType());
        assertTrue(msg.botMentioned(), "a DM to a business number is implicitly addressed");
        assertEquals("PNID-1", msg.phoneNumberId());
        assertEquals("Ada Lovelace", msg.senderDisplayName());
        assertTrue(msg.media().isEmpty());
    }

    @Test
    void parsesImageWithCaptionIntoPendingMedia() {
        var msg = parseOnly(envelope("""
                {"from":"447900000001","id":"wamid.IMG","timestamp":"1","type":"image",
                 "image":{"id":"MEDIA-9","mime_type":"image/jpeg","sha256":"x","caption":"a cat"}}
                """));
        assertNotNull(msg);
        assertEquals(WhatsAppInboundMessage.MessageType.IMAGE, msg.type());
        assertEquals("a cat", msg.text(), "caption becomes the message text");
        assertEquals(1, msg.media().size());
        var media = msg.media().getFirst();
        assertEquals("MEDIA-9", media.mediaId());
        assertEquals("image/jpeg", media.mimeType());
        assertFalse(media.voiceNote());
        assertNull(media.filename());
    }

    @Test
    void parsesDocumentCapturesFilename() {
        var msg = parseOnly(envelope("""
                {"from":"447900000001","id":"wamid.DOC","timestamp":"1","type":"document",
                 "document":{"id":"MEDIA-DOC","mime_type":"application/pdf","filename":"invoice.pdf","caption":"see attached"}}
                """));
        assertNotNull(msg);
        assertEquals(WhatsAppInboundMessage.MessageType.DOCUMENT, msg.type());
        assertEquals("see attached", msg.text());
        assertEquals("invoice.pdf", msg.media().getFirst().filename());
    }

    @Test
    void parsesVoiceNoteAudioFlagsVoiceNote() {
        var msg = parseOnly(envelope("""
                {"from":"447900000001","id":"wamid.PTT","timestamp":"1","type":"audio",
                 "audio":{"id":"MEDIA-PTT","mime_type":"audio/ogg; codecs=opus","voice":true}}
                """));
        assertNotNull(msg);
        assertEquals(WhatsAppInboundMessage.MessageType.AUDIO, msg.type());
        assertTrue(msg.media().getFirst().voiceNote(), "voice:true must flag the PendingMedia as a voice note");
        assertNull(msg.text(), "audio carries no caption");
    }

    @Test
    void parsesNonVoiceAudioWithoutVoiceFlag() {
        var msg = parseOnly(envelope("""
                {"from":"447900000001","id":"wamid.AUD","timestamp":"1","type":"audio",
                 "audio":{"id":"MEDIA-AUD","mime_type":"audio/mpeg"}}
                """));
        assertNotNull(msg);
        assertFalse(msg.media().getFirst().voiceNote(), "absent voice flag → not a voice note");
    }

    @Test
    void parsesLocation() {
        var msg = parseOnly(envelope("""
                {"from":"447900000001","id":"wamid.LOC","timestamp":"1","type":"location",
                 "location":{"latitude":51.5007,"longitude":-0.1246,"name":"Big Ben","address":"London"}}
                """));
        assertNotNull(msg);
        assertEquals(WhatsAppInboundMessage.MessageType.LOCATION, msg.type());
        assertNotNull(msg.location());
        assertEquals(51.5007, msg.location().latitude(), 1e-6);
        assertEquals(-0.1246, msg.location().longitude(), 1e-6);
        assertEquals("Big Ben", msg.location().name());
        assertEquals("London", msg.location().address());
    }

    /**
     * JCLAW-1163: the sibling of {@code WhatsAppCobaltParserTest.theSdkRefusesAReactionWithoutAKey},
     * whose SDK cannot build a reaction without a target.
     */
    @Test
    void reactionWithoutATargetIsDropped() {
        var msg = parseOnly(envelope("""
                {"from":"447900000001","id":"wamid.RXN3","timestamp":"1","type":"reaction",
                 "reaction":{"emoji":"\\uD83D\\uDC4D"}}
                """));
        assertNull(msg, "a reaction with no message_id must be dropped");
    }

    @Test
    void parsesReaction() {
        var msg = parseOnly(envelope("""
                {"from":"447900000001","id":"wamid.RXN","timestamp":"1","type":"reaction",
                 "reaction":{"message_id":"wamid.TARGET","emoji":"\\uD83D\\uDC4D"}}
                """));
        assertNotNull(msg);
        assertEquals(WhatsAppInboundMessage.MessageType.REACTION, msg.type());
        assertNotNull(msg.reaction());
        assertEquals("wamid.TARGET", msg.reaction().targetMessageId());
        assertEquals("👍", msg.reaction().emoji());
    }

    @Test
    void parsesReactionRemovalAsBlankEmoji() {
        // A removed reaction omits the emoji field.
        var msg = parseOnly(envelope("""
                {"from":"447900000001","id":"wamid.RXN2","timestamp":"1","type":"reaction",
                 "reaction":{"message_id":"wamid.TARGET"}}
                """));
        assertNotNull(msg);
        assertEquals("", msg.reaction().emoji(), "a removed reaction normalizes to a blank emoji");
    }

    @Test
    void parsesInteractiveButtonReplyAsTextWithTitle() {
        var msg = parseOnly(envelope("""
                {"from":"447900000001","id":"wamid.BTN","timestamp":"1","type":"interactive",
                 "interactive":{"type":"button_reply","button_reply":{"id":"opt_yes","title":"Yes please"}}}
                """));
        assertNotNull(msg);
        assertEquals(WhatsAppInboundMessage.MessageType.TEXT, msg.type());
        assertEquals("Yes please", msg.text(), "button reply maps to TEXT carrying the tapped title");
    }

    @Test
    void parsesInteractiveListReplyAsTextWithTitle() {
        var msg = parseOnly(envelope("""
                {"from":"447900000001","id":"wamid.LST","timestamp":"1","type":"interactive",
                 "interactive":{"type":"list_reply","list_reply":{"id":"row1","title":"Option One","description":"d"}}}
                """));
        assertNotNull(msg);
        assertEquals(WhatsAppInboundMessage.MessageType.TEXT, msg.type());
        assertEquals("Option One", msg.text());
    }

    @Test
    void capturesQuotedMessageIdFromContext() {
        var msg = parseOnly(envelope("""
                {"from":"447900000001","id":"wamid.REPLY","timestamp":"1","type":"text",
                 "context":{"from":"15550100","id":"wamid.QUOTED"},"text":{"body":"replying"}}
                """));
        assertNotNull(msg);
        assertEquals("wamid.QUOTED", msg.quotedMessageId());
    }

    @Test
    void statusUpdatePayloadReturnsNull() {
        // Delivery/read status callbacks carry "statuses", not "messages".
        var status = json("""
                {"entry":[{"id":"WABA","changes":[{"field":"messages","value":{
                  "messaging_product":"whatsapp",
                  "metadata":{"phone_number_id":"PNID-1"},
                  "statuses":[{"id":"wamid.X","status":"delivered","recipient_id":"447900000001"}]
                }}]}]}
                """);
        assertNull(parseOnly(status), "a status callback has no user message");
    }

    @Test
    void unsupportedTypeReturnsNull() {
        var msg = parseOnly(envelope("""
                {"from":"447900000001","id":"wamid.SYS","timestamp":"1","type":"system",
                 "system":{"body":"user changed number"}}
                """));
        assertNull(msg, "an unmapped type (system) drops to null");
    }

    @Test
    void malformedPayloadReturnsNullInsteadOfThrowing() {
        assertNull(parseOnly(json("{}")));
        assertNull(parseOnly(json("{\"entry\":[]}")));
    }

    // ── JCLAW-1411: delivery statuses ──

    /** Meta's own failed-status example ("Status messages webhook reference"), verbatim. */
    static final String META_FAILED_EXAMPLE = """
            {"object":"whatsapp_business_account","entry":[{"id":"102290129340398","changes":[{"value":{
              "messaging_product":"whatsapp",
              "metadata":{"display_phone_number":"15550783881","phone_number_id":"106540352242922"},
              "statuses":[{
                "id":"wamid.HBgLMTY1MDM4Nzk0MzkVAgARGBI0QUQ2MjA4NEYyRkExNjMyREUA",
                "status":"failed",
                "timestamp":"1751142888",
                "recipient_id":"16505551234",
                "errors":[{
                  "code":131049,
                  "title":"This message was not delivered to maintain healthy ecosystem engagement.",
                  "message":"This message was not delivered to maintain healthy ecosystem engagement.",
                  "error_data":{"details":"In order to maintain a healthy ecosystem engagement, the message failed to be delivered."},
                  "href":"/documentation/business-messaging/whatsapp/support/error-codes"}]}]},
              "field":"messages"}]}]}
            """;

    /** Meta's own delivered-status example, verbatim. */
    static final String META_DELIVERED_EXAMPLE = """
            {"object":"whatsapp_business_account","entry":[{"id":"102290129340398","changes":[{"value":{
              "messaging_product":"whatsapp",
              "metadata":{"display_phone_number":"15550783881","phone_number_id":"106540352242922"},
              "statuses":[{
                "id":"wamid.HBgLMTY1MDM4Nzk0MzkVAgARGBI3MTE5MjVBOTE3MDk5QUVFM0YA",
                "status":"delivered",
                "timestamp":"1750263773",
                "recipient_id":"16505551234",
                "conversation":{"id":"6ceb9d929c9bdc4f90e967a32f8639b4","origin":{"type":"service"}},
                "pricing":{"billable":true,"pricing_model":"CBP","category":"service"}}]},
              "field":"messages"}]}]}
            """;

    private static JsonObject statuses(String statusesJson) {
        return json("""
                {"object":"whatsapp_business_account","entry":[{"id":"WABA","changes":[{"field":"messages","value":{
                  "messaging_product":"whatsapp",
                  "metadata":{"display_phone_number":"15550100","phone_number_id":"PNID-1"},
                  "statuses":%s
                }}]}]}
                """.formatted(statusesJson));
    }

    private static List<WhatsAppDeliveryStatus> statusesIn(JsonObject payload) {
        return WhatsAppCloudApiParser.parseStatuses(payload).stream()
                .map(WhatsAppCloudApiParser.ReceivedStatus::status).toList();
    }

    @Test
    void parsesMetasFailedStatusExample() {
        var list = statusesIn(json(META_FAILED_EXAMPLE));
        assertEquals(1, list.size());
        var s = list.getFirst();
        assertEquals("wamid.HBgLMTY1MDM4Nzk0MzkVAgARGBI0QUQ2MjA4NEYyRkExNjMyREUA", s.messageId());
        assertEquals("failed", s.status());
        assertTrue(s.failed());
        assertEquals("16505551234", s.recipientId());
        assertEquals(Instant.ofEpochSecond(1751142888L), s.timestamp());
        assertEquals(131049, s.errorCode());
        assertEquals("This message was not delivered to maintain healthy ecosystem engagement.", s.errorTitle());
        assertEquals("In order to maintain a healthy ecosystem engagement, the message failed to be delivered.",
                s.errorDetails());
    }

    @Test
    void parsesMetasDeliveredStatusExample() {
        var list = statusesIn(json(META_DELIVERED_EXAMPLE));
        assertEquals(1, list.size());
        var s = list.getFirst();
        assertEquals("wamid.HBgLMTY1MDM4Nzk0MzkVAgARGBI3MTE5MjVBOTE3MDk5QUVFM0YA", s.messageId());
        assertEquals("delivered", s.status());
        assertFalse(s.failed());
        assertEquals("16505551234", s.recipientId());
        assertEquals(Instant.ofEpochSecond(1750263773L), s.timestamp());
        assertNull(s.errorCode());
        assertNull(s.errorTitle());
        assertNull(s.errorDetails());
    }

    @Test
    void failedStatusWithoutErrorsHasNullErrorFields() {
        var list = statusesIn(statuses("""
                [{"id":"wamid.NOERR","status":"failed","timestamp":"100","recipient_id":"447900000001"}]
                """));
        assertEquals(1, list.size());
        var s = list.getFirst();
        assertTrue(s.failed());
        assertEquals("447900000001", s.recipientId());
        assertNull(s.errorCode());
        assertNull(s.errorTitle());
        assertNull(s.errorDetails());
    }

    @Test
    void parsesEveryStatusInOrder() {
        var list = statusesIn(statuses("""
                [{"id":"wamid.A","status":"delivered","timestamp":"1"},
                 {"id":"wamid.B","status":"failed","timestamp":"2","errors":[{"code":131042,"title":"pay"}]},
                 {"id":"wamid.C","status":"failed","timestamp":"3"}]
                """));
        assertEquals(List.of("wamid.A", "wamid.B", "wamid.C"),
                list.stream().map(WhatsAppDeliveryStatus::messageId).toList());
        assertEquals(131042, list.get(1).errorCode());
        assertNull(list.get(1).errorDetails());
    }

    @Test
    void malformedStatusesNeverThrow() {
        assertTrue(WhatsAppCloudApiParser.parseStatuses(statuses("{\"id\":\"x\"}")).isEmpty(),
                "statuses not an array");
        assertTrue(WhatsAppCloudApiParser.parseStatuses(json("{\"entry\":\"nope\"}")).isEmpty());
        var list = statusesIn(statuses("""
                ["not an object",
                 {"status":"failed"},
                 {"id":"  ","status":"failed"},
                 {"id":"wamid.NOSTATUS"},
                 {"id":"wamid.BADCODE","status":"failed","timestamp":"abc","errors":[{"code":"x","title":"t"}]},
                 {"id":"wamid.OBJ","status":"failed","recipient_id":{"a":1},"errors":"nope"}]
                """));
        assertEquals(2, list.size());
        var bad = list.getFirst();
        assertEquals("wamid.BADCODE", bad.messageId());
        assertNull(bad.errorCode(), "a non-numeric code yields null");
        assertEquals("t", bad.errorTitle());
        assertNull(bad.timestamp(), "a non-numeric timestamp yields null");
        var obj = list.get(1);
        assertEquals("wamid.OBJ", obj.messageId());
        assertNull(obj.recipientId());
        assertNull(obj.errorCode());
    }

    @Test
    void messagesOnlyPayloadHasNoStatuses() {
        assertTrue(WhatsAppCloudApiParser.parseStatuses(envelope("""
                {"from":"447900000001","id":"wamid.TEXT","timestamp":"1","type":"text","text":{"body":"hi"}}
                """)).isEmpty());
    }

    @Test
    void parseStillIgnoresAStatusPayload() {
        assertNull(parseOnly(json(META_FAILED_EXAMPLE)));
    }

    // ── JCLAW-1520: every entry, change and message, each with its own timestamp ──

    private static String text(String id, String from, String timestamp) {
        return """
                {"from":"%s","id":"%s","timestamp":"%s","type":"text","text":{"body":"body of %s"}}
                """.formatted(from, id, timestamp, id);
    }

    private static String change(String phoneNumberId, String... messages) {
        return """
                {"field":"messages","value":{"messaging_product":"whatsapp",
                  "metadata":{"phone_number_id":"%s"},"messages":[%s]}}
                """.formatted(phoneNumberId, String.join(",", messages));
    }

    private static JsonObject entries(String... changesPerEntry) {
        var entries = Arrays.stream(changesPerEntry)
                .map(changes -> "{\"id\":\"WABA\",\"changes\":[" + changes + "]}").toList();
        return json("{\"object\":\"whatsapp_business_account\",\"entry\":[" + String.join(",", entries) + "]}");
    }

    private static List<String> ids(List<WhatsAppCloudApiParser.Received> received) {
        return received.stream().map(r -> r.message().messageId()).toList();
    }

    @Test
    void everyMessageUnderOneChangeIsParsedInOrderWithItsOwnTimestamp() {
        var received = WhatsAppCloudApiParser.parse(envelope(
                text("wamid.A", "447900000001", "1751142000") + "," + text("wamid.B", "447900000002", "1751142060")));

        assertEquals(List.of("wamid.A", "wamid.B"), ids(received));
        assertEquals(Instant.ofEpochSecond(1751142000L), received.getFirst().sentAt());
        assertEquals(Instant.ofEpochSecond(1751142060L), received.get(1).sentAt());
        assertEquals("body of wamid.B", received.get(1).message().text());
        assertEquals("447900000002", received.get(1).message().from());
    }

    @Test
    void messagesUnderEveryChangeAndEveryEntryAreParsedWithTheirOwnPhoneNumberId() {
        var received = WhatsAppCloudApiParser.parse(entries(
                change("PNID-1", text("wamid.E0C0", "1", "10")) + "," + change("PNID-2", text("wamid.E0C1", "2", "20")),
                change("PNID-3", text("wamid.E1C0", "3", "30"))));

        assertEquals(List.of("wamid.E0C0", "wamid.E0C1", "wamid.E1C0"), ids(received));
        assertEquals(List.of("PNID-1", "PNID-2", "PNID-3"),
                received.stream().map(r -> r.message().phoneNumberId()).toList());
    }

    @Test
    void aMissingOrUnparseableTimestampIsCarriedAsNull() {
        var received = WhatsAppCloudApiParser.parse(envelope("""
                {"from":"447900000001","id":"wamid.NOTS","type":"text","text":{"body":"a"}},
                {"from":"447900000001","id":"wamid.BADTS","timestamp":"soon","type":"text","text":{"body":"b"}}
                """));

        assertEquals(List.of("wamid.NOTS", "wamid.BADTS"), ids(received));
        assertNull(received.getFirst().sentAt());
        assertNull(received.get(1).sentAt());
    }

    @Test
    void aMalformedOrUnsupportedMessageDoesNotDropItsSiblings() {
        var received = WhatsAppCloudApiParser.parse(envelope("""
                "not an object",
                %s,
                {"from":"447900000001","id":"wamid.SYS","timestamp":"1","type":"system","system":{"body":"x"}},
                {"from":"447900000001","id":"wamid.NOTYPE","timestamp":"1"},
                {"from":"447900000001","id":"wamid.BADLOC","timestamp":"1","type":"location","location":{"latitude":"north","longitude":1}},
                %s
                """.formatted(text("wamid.OK1", "447900000001", "1"), text("wamid.OK2", "447900000001", "2"))));

        assertEquals(List.of("wamid.OK1", "wamid.OK2"), ids(received));
    }

    @Test
    void aMalformedEntryOrChangeDoesNotDropTheNextOne() {
        var payload = json("""
                {"entry":["nope",{"changes":"nope"},{"changes":["nope",{"value":"nope"},%s]}]}
                """.formatted(change("PNID-1", text("wamid.LAST", "1", "1"))));

        assertEquals(List.of("wamid.LAST"), ids(WhatsAppCloudApiParser.parse(payload)));
    }

    @Test
    void eachSenderTakesTheContactNameCarryingTheirWaIdAndAnUnmatchedOneTheFirst() {
        var received = WhatsAppCloudApiParser.parse(json("""
                {"entry":[{"changes":[{"value":{"metadata":{"phone_number_id":"PNID-1"},
                  "contacts":[{"profile":{"name":"Ada"},"wa_id":"111"},{"profile":{"name":"Grace"},"wa_id":"222"}],
                  "messages":[%s,%s,%s]}}]}]}
                """.formatted(text("wamid.G", "222", "1"), text("wamid.A", "111", "1"), text("wamid.X", "333", "1"))));

        assertEquals(List.of("Grace", "Ada", "Ada"),
                received.stream().map(r -> r.message().senderDisplayName()).toList());
    }

    // ── JF-72: statuses and routing numbers are read from every value ──

    private static String failedStatus(String phoneNumberId, String id) {
        return """
                {"field":"messages","value":{"metadata":{"phone_number_id":"%s"},"statuses":[{"id":"%s","status":"failed"}]}}
                """.formatted(phoneNumberId, id);
    }

    private static WhatsAppCloudApiParser.ReceivedStatus failedFor(String phoneNumberId, String id) {
        return new WhatsAppCloudApiParser.ReceivedStatus(
                new WhatsAppDeliveryStatus(id, "failed", null, null, null, null, null), phoneNumberId);
    }

    @Test
    void aFailedStatusUnderTheSecondEntryIsReturnedWithThatEntrysPhoneNumberId() {
        var payload = entries(change("PNID-1", text("wamid.MSG", "1", "1")), failedStatus("PNID-2", "wamid.E1"));

        assertEquals(List.of(failedFor("PNID-2", "wamid.E1")), WhatsAppCloudApiParser.parseStatuses(payload));
    }

    @Test
    void statusesUnderEveryChangeAndEveryEntryAreReturnedInOrderEachWithItsOwnPhoneNumberId() {
        var payload = entries(failedStatus("PNID-1", "wamid.E0C0") + "," + failedStatus("PNID-2", "wamid.E0C1"),
                failedStatus("PNID-3", "wamid.E1C0"));

        assertEquals(List.of(failedFor("PNID-1", "wamid.E0C0"), failedFor("PNID-2", "wamid.E0C1"),
                failedFor("PNID-3", "wamid.E1C0")), WhatsAppCloudApiParser.parseStatuses(payload));
    }

    @Test
    void aMalformedHopDoesNotDropTheNextValuesStatusesAndAValueNamingNoNumberYieldsThemWithNone() {
        var payload = json("""
                {"entry":["nope",{"changes":["nope",{"value":"nope"},{"value":{"statuses":"nope"}},
                  {"value":{"metadata":"nope","statuses":[{"id":"wamid.NONUMBER","status":"failed"}]}},%s]}]}
                """.formatted(failedStatus("PNID-1", "wamid.LAST")));

        assertEquals(List.of(failedFor(null, "wamid.NONUMBER"), failedFor("PNID-1", "wamid.LAST")),
                WhatsAppCloudApiParser.parseStatuses(payload));
    }

    @Test
    void phoneNumberIdsHoldsOnePlacePerValueAndNullWhereAValueNamesNone() {
        var payload = json("""
                {"entry":["nope",{"changes":[1,{"value":{}},{"value":{"metadata":1}},
                  {"value":{"metadata":{"phone_number_id":{}}}},{"value":{"metadata":{"phone_number_id":" "}}},%s,%s]},
                  {"changes":[%s]}]}
                """.formatted(change("PNID-1"), change("PNID-1"), change("PNID-2")));

        assertEquals(Arrays.asList(null, null, null, null, "PNID-1", "PNID-1", "PNID-2"),
                WhatsAppCloudApiParser.phoneNumberIds(payload));
    }

    @Test
    void aPayloadWithNoReadableValueNamesNoPhoneNumber() {
        for (var payload : List.of("{}", "{\"entry\":1}", "{\"entry\":[]}", "{\"entry\":[{\"changes\":[1]}]}")) {
            assertEquals(List.of(), WhatsAppCloudApiParser.phoneNumberIds(json(payload)), payload);
        }
    }
}
