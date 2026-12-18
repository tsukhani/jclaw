import channels.SlackMemberNames;
import channels.SlackWebApi;
import com.slack.api.methods.response.users.UsersInfoResponse;
import com.slack.api.util.json.GsonFactory;
import org.jspecify.annotations.Nullable;
import org.junit.jupiter.api.Test;
import play.test.UnitTest;
import services.EventLogger;
import utils.AppClock;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.BooleanSupplier;
import java.util.function.Supplier;

/**
 * JF-1246: a Slack member's name for the Queue panel comes from {@code users.info}, held per binding, team and member
 * for {@link SlackMemberNames#NAME_TTL}, a failed lookup for {@link SlackMemberNames#FAILURE_TTL}, at most
 * {@link SlackMemberNames#MAX_MEMBERS} members at once. The inbound path is in {@code ChannelQueueSenderNameTest}.
 */
class SlackMemberNamesTest extends UnitTest {

    private static final AtomicLong BINDINGS = new AtomicLong(-1_246_000_000L);
    private static final String TEAM = "T1246";
    private static final String TOKEN = "xoxb-" + "jf1246-names";
    private static final Instant ASKED = Instant.parse("2026-12-18T09:00:00Z");

    @Test
    void usersInfoNamesAMemberByDisplayNameElseProfileRealNameElseRealName() {
        assertEquals(List.of(
                        new SlackWebApi.UserNameLookup("Mei Lin", null),
                        new SlackWebApi.UserNameLookup("Arjun Nair", null),
                        new SlackWebApi.UserNameLookup("Siti Aminah", null),
                        new SlackWebApi.UserNameLookup(null, null),
                        new SlackWebApi.UserNameLookup(null, "missing_scope")),
                List.of(
                        nameIn("""
                                {"ok":true,"user":{"id":"U701","real_name":"Mei Lin Tan",
                                 "profile":{"display_name":"Mei Lin","real_name":"Mei Lin Tan"}}}"""),
                        nameIn("""
                                {"ok":true,"user":{"id":"U702","real_name":"Arjun N.",
                                 "profile":{"display_name":"  ","real_name":"Arjun Nair"}}}"""),
                        nameIn("""
                                {"ok":true,"user":{"id":"U703","real_name":"Siti Aminah",
                                 "profile":{"display_name":"","real_name":""}}}"""),
                        nameIn("""
                                {"ok":true,"user":{"id":"U704","profile":{}}}"""),
                        nameIn("""
                                {"ok":false,"error":"missing_scope","needed":"users:read","provided":"chat:write"}""")));
    }

    @Test
    void aNameIsServedUntilFifteenMinutesAfterItWasAskedForThenAskedForAgain() throws Exception {
        var binding = BINDINGS.decrementAndGet();
        try (var slack = SlackUserInfoFixture.answering((_, _) -> SlackUserInfoFixture.named("Mei Lin"))) {
            assertEquals("Mei Lin", at(ASKED, () -> SlackMemberNames.lookUp(binding, TEAM, TOKEN, "U711")));

            var justBefore = ASKED.plus(SlackMemberNames.NAME_TTL).minusNanos(1);
            assertEquals(new SlackMemberNames.Held("Mei Lin", ASKED.plus(Duration.ofMinutes(15))),
                    at(justBefore, () -> SlackMemberNames.held(binding, TEAM, "U711")));
            assertEquals("Mei Lin", at(justBefore, () -> SlackMemberNames.nameOrFill(binding, TEAM, TOKEN, "U711")));
            assertEquals(1, slack.calls());

            var expiry = ASKED.plus(SlackMemberNames.NAME_TTL);
            assertNull(at(expiry, () -> SlackMemberNames.held(binding, TEAM, "U711")));
            assertNull(at(expiry, () -> SlackMemberNames.nameOrFill(binding, TEAM, TOKEN, "U711")),
                    "the message that finds the name expired waits unnamed while it is asked for again");
            assertTrue(await(() -> slack.calls() == 2 && heldAt(expiry, binding, "U711") != null));
            assertEquals(new SlackMemberNames.Held("Mei Lin", expiry.plus(Duration.ofMinutes(15))),
                    heldAt(expiry, binding, "U711"));
        }
    }

    @Test
    void aFailedLookupIsServedForOneMinuteThenAskedForAgain() {
        var binding = BINDINGS.decrementAndGet();
        try (var slack = SlackUserInfoFixture.answering((_, _) -> SlackUserInfoFixture.refused("missing_scope"))) {
            assertNull(at(ASKED, () -> SlackMemberNames.lookUp(binding, TEAM, TOKEN, "U721")));

            var justBefore = ASKED.plus(SlackMemberNames.FAILURE_TTL).minusNanos(1);
            assertEquals(new SlackMemberNames.Held(null, ASKED.plus(Duration.ofMinutes(1))),
                    heldAt(justBefore, binding, "U721"));
            assertNull(heldAt(ASKED.plus(SlackMemberNames.FAILURE_TTL), binding, "U721"));
            assertEquals(1, slack.calls());
        }
    }

    @Test
    void twoThousandFortyEightMembersAreHeldAndOneMoreDropsTheOneReadLeastRecently() {
        var binding = BINDINGS.decrementAndGet();
        assertEquals(2048, SlackMemberNames.MAX_MEMBERS);
        try (var _ = SlackUserInfoFixture.answering((_, userId) -> SlackUserInfoFixture.named("Member " + userId))) {
            var members = new ArrayList<String>();
            for (var i = 0; i < SlackMemberNames.MAX_MEMBERS; i++) {
                var member = "U8" + i;
                members.add(member);
                at(ASKED, () -> SlackMemberNames.lookUp(binding, TEAM, TOKEN, member));
            }
            assertEquals(members.stream().map(m -> "Member " + m).toList(), heldNames(binding, members));

            heldAt(ASKED, binding, members.getFirst());
            at(ASKED, () -> SlackMemberNames.lookUp(binding, TEAM, TOKEN, "U9999"));

            var expected = new ArrayList<@Nullable String>();
            for (var member : members) expected.add(member.equals(members.get(1)) ? null : "Member " + member);
            expected.add("Member U9999");
            var all = new ArrayList<>(members);
            all.add("U9999");
            assertEquals(expected, heldNames(binding, all));
        }
    }

    @Test
    void aMemberIsHeldOnlyForTheBindingAndTeamTheirNameWasLookedUpFor() {
        var binding = BINDINGS.decrementAndGet();
        var other = BINDINGS.decrementAndGet();
        try (var _ = SlackUserInfoFixture.answering((_, _) -> SlackUserInfoFixture.named("Mei Lin"))) {
            at(ASKED, () -> SlackMemberNames.lookUp(binding, TEAM, TOKEN, "U731"));

            assertEquals(Arrays.asList("Mei Lin", null, null), Arrays.asList(
                    nameHeld(binding, TEAM, "U731"), nameHeld(other, TEAM, "U731"), nameHeld(binding, "T9999", "U731")));
        }
    }

    @Test
    void aBlankTokenOrMemberAsksSlackNothing() {
        var binding = BINDINGS.decrementAndGet();
        try (var slack = SlackUserInfoFixture.namingNoOne()) {
            assertNull(SlackMemberNames.nameOrFill(binding, TEAM, "", "U741"));
            assertNull(SlackMemberNames.nameOrFill(binding, TEAM, "  ", "U741"));
            assertNull(SlackMemberNames.nameOrFill(binding, TEAM, null, "U741"));
            assertNull(SlackMemberNames.nameOrFill(binding, TEAM, TOKEN, ""));
            assertNull(SlackMemberNames.nameOrFill(binding, TEAM, TOKEN, null));
            assertEquals(0, slack.calls());
            assertNull(SlackMemberNames.held(binding, TEAM, "U741"));
        }
    }

    @Test
    void failedLookupsWarnOncePerBindingNamingTheMissingScopeOrTheFailure() {
        var scopeless = BINDINGS.decrementAndGet();
        var unreachable = BINDINGS.decrementAndGet();
        var named = BINDINGS.decrementAndGet();
        try (var _ = SlackUserInfoFixture.answering((_, userId) -> switch (userId) {
            case "U751", "U753" -> SlackUserInfoFixture.refused("missing_scope");
            case "U752" -> SlackUserInfoFixture.refused("ratelimited");
            case "U761" -> throw new IllegalStateException("connection reset");
            default -> SlackUserInfoFixture.named("Mei Lin");
        })) {
            var warnings = EventLogger.captureForTest(() -> {
                SlackMemberNames.lookUp(scopeless, TEAM, TOKEN, "U751");
                SlackMemberNames.lookUp(scopeless, TEAM, TOKEN, "U752");
                SlackMemberNames.lookUp(scopeless, TEAM, TOKEN, "U753");
                SlackMemberNames.lookUp(unreachable, TEAM, TOKEN, "U761");
                SlackMemberNames.lookUp(named, TEAM, TOKEN, "U771");
            });

            assertEquals(List.of(
                            "WARN channel slack Slack binding " + scopeless + " cannot look up its members' names: the "
                                    + "Slack app is missing the users:read scope. Add it under OAuth & Permissions → "
                                    + "Bot Token Scopes, then reinstall the app to the workspace.",
                            "WARN channel slack Slack binding " + unreachable + " cannot look up its members' names: "
                                    + "users.info failed (connection reset)."),
                    warnings.stream().map(e -> e.level() + " " + e.category() + " " + e.channel() + " " + e.message())
                            .toList());
        }
    }

    private static SlackWebApi.UserNameLookup nameIn(String json) {
        return SlackWebApi.userNameResult(GsonFactory.createSnakeCase().fromJson(json, UsersInfoResponse.class));
    }

    private static @Nullable String nameHeld(long binding, String team, String member) {
        var held = heldAt(ASKED, binding, team, member);
        return held == null ? null : held.name();
    }

    private static List<@Nullable String> heldNames(long binding, List<String> members) {
        var names = new ArrayList<@Nullable String>();
        for (var member : members) names.add(nameHeld(binding, TEAM, member));
        return names;
    }

    private static SlackMemberNames.@Nullable Held heldAt(Instant now, long binding, String member) {
        return heldAt(now, binding, TEAM, member);
    }

    private static SlackMemberNames.@Nullable Held heldAt(Instant now, long binding, String team, String member) {
        return at(now, () -> SlackMemberNames.held(binding, team, member));
    }

    private static <T> T at(Instant now, Supplier<T> body) {
        return AppClock.callWith(Clock.fixed(now, ZoneOffset.UTC), body::get);
    }

    private static boolean await(BooleanSupplier condition) throws InterruptedException {
        var deadline = System.nanoTime() + Duration.ofSeconds(30).toNanos();
        while (System.nanoTime() < deadline) {
            if (condition.getAsBoolean()) return true;
            Thread.sleep(20);
        }
        return false;
    }
}
