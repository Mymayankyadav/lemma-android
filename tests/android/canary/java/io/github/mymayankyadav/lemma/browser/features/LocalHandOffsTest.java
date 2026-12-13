package io.github.mymayankyadav.lemma.browser.features;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.Arrays;
import java.util.HashSet;
import java.util.Set;
import java.util.UUID;
import org.json.JSONObject;
import org.junit.Test;

/** A34 · Ask hands the question to Claude with the page and the attachments when Core cannot record the turn. */
public final class LocalHandOffsTest {
    private static final String PAGE = "https://shop.example/kettle";

    private static String capture(UUID id, String kind, String url, String title, String text, boolean image) throws Exception {
        JSONObject wire = new JSONObject().put("capture_id", id.toString()).put("kind", kind).put("url", url).put("title", title);
        if (text != null) wire.put("text", text);
        JSONObject envelope = new JSONObject().put("kind", "capture").put("capture", wire);
        if (image) envelope.put("image_base64", "AAAA");
        return envelope.toString();
    }

    private static String turn(String question, String url, String title, UUID... captures) throws Exception {
        JSONObject wire = new JSONObject().put("turn_id", UUID.randomUUID().toString()).put("question", question)
            .put("capture_ids", new org.json.JSONArray(Arrays.stream(captures).map(UUID::toString).toArray()))
            .put("url", url).put("title", title);
        return new JSONObject().put("kind", "handoff_turn").put("turn", wire).toString();
    }

    @Test public void theReplyHasExactlyTheFieldsTheCompanionReads() throws Exception {
        LocalHandOffs handOffs = new LocalHandOffs();
        UUID id = UUID.randomUUID();
        assertTrue(handOffs.noteCapture(capture(id, "selection", PAGE, "Kettle", "1.5 L, 1800 W", false)));
        JSONObject reply = new JSONObject(handOffs.turn(turn("Is this a good deal?", PAGE, "Kettle", id)));
        Set<String> keys = new HashSet<>();
        reply.keys().forEachRemaining(keys::add);
        assertEquals(Set.of("code", "question", "capture_ids", "url", "title", "state", "expires_at"), keys);
        assertTrue(reply.getString("code").matches("[A-Z0-9]{3}-[A-Z0-9]{3}"));
        assertEquals("open", reply.getString("state"));
        assertEquals("Is this a good deal?", reply.getString("question"));
        assertEquals(id.toString(), reply.getJSONArray("capture_ids").getString(0));
        assertTrue(reply.getString("expires_at").matches("[0-9]{4}-[0-9]{2}-[0-9]{2}T[0-9]{2}:[0-9]{2}:[0-9]{2}Z"));
    }

    @Test public void aCaptureIsNotATurn() throws Exception {
        assertFalse(new LocalHandOffs().noteCapture(turn("q", PAGE, "t")));
    }

    @Test public void theCodeTurnsBackIntoTheQuestionWithPageAndAttachmentText() throws Exception {
        LocalHandOffs handOffs = new LocalHandOffs();
        UUID selection = UUID.randomUUID();
        UUID picture = UUID.randomUUID();
        handOffs.noteCapture(capture(selection, "selection", PAGE, "Kettle", "1.5 L, 1800 W, stainless steel", false));
        handOffs.noteCapture(capture(picture, "image", "https://shop.example/kettle.jpg", "", null, true));
        String code = new JSONObject(handOffs.turn(turn("Is this a good deal?", PAGE, "Electric kettle, 1.5 L", selection, picture)))
            .getString("code");
        String prompt = handOffs.promptFor("Answer my Lemma browser question: " + code);
        assertNotNull(prompt);
        assertTrue(prompt, prompt.startsWith("Is this a good deal?"));
        assertTrue(prompt, prompt.contains("Electric kettle, 1.5 L"));
        assertTrue(prompt, prompt.contains(PAGE));
        assertTrue(prompt, prompt.contains("Selection: \"1.5 L, 1800 W, stainless steel\""));
        assertTrue(prompt, prompt.contains("Image from https://shop.example/kettle.jpg (a picture"));
    }

    @Test public void theHandOffPromptSurvivesTheChatLink() throws Exception {
        LocalHandOffs handOffs = new LocalHandOffs();
        UUID id = UUID.randomUUID();
        handOffs.noteCapture(capture(id, "selection", PAGE, "t", "price & stock = 100% + more #1", false));
        String code = new JSONObject(handOffs.turn(turn("Why? What's this?", PAGE, "Kettle", id))).getString("code");
        String prompt = handOffs.promptFor(code);
        var uri = CompanionChatLink.forPrompt(prompt);
        assertEquals("claude.ai", uri.getRawAuthority());
        assertEquals(prompt, URLDecoder.decode(uri.getRawQuery().substring(2), StandardCharsets.UTF_8.name()));
    }

    @Test public void aCodeThatCoreIssuedIsLeftAlone() {
        assertNull(new LocalHandOffs().promptFor("Answer my Lemma browser question: K7Q-2PX"));
    }

    @Test public void aHandOffExpires() throws Exception {
        Instant[] clock = {Instant.parse("2026-12-13T10:00:00Z")};
        LocalHandOffs handOffs = new LocalHandOffs(() -> clock[0], LocalHandOffs::randomCode);
        String code = new JSONObject(handOffs.turn(turn("q", PAGE, "t"))).getString("code");
        assertNotNull(handOffs.promptFor(code));
        clock[0] = clock[0].plusSeconds(11 * 60);
        assertNull(handOffs.promptFor(code));
    }

    @Test public void longAttachmentsAreCutToTheChatLinkBudget() throws Exception {
        LocalHandOffs handOffs = new LocalHandOffs();
        UUID[] ids = new UUID[4];
        for (int i = 0; i < ids.length; i++) {
            ids[i] = UUID.randomUUID();
            handOffs.noteCapture(capture(ids[i], "selection", PAGE, "t", "x".repeat(8000), false));
        }
        String prompt = handOffs.promptFor(new JSONObject(handOffs.turn(turn("q", PAGE, "t", ids))).getString("code"));
        assertTrue(prompt.length() < HandOffPrompt.CONTEXT_LIMIT + 1500);
        assertTrue(prompt.contains("[cut]"));
    }

    @Test public void twoHandOffsGetTwoCodes() throws Exception {
        LocalHandOffs handOffs = new LocalHandOffs();
        String one = new JSONObject(handOffs.turn(turn("first", PAGE, "t"))).getString("code");
        String two = new JSONObject(handOffs.turn(turn("second", PAGE, "t"))).getString("code");
        assertTrue(!one.equals(two));
        assertTrue(handOffs.promptFor(one).startsWith("first"));
        assertTrue(handOffs.promptFor(two).startsWith("second"));
    }
}
