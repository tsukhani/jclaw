package services;

import agents.MessageDeduplicator;
import agents.ToolImages;
import models.Agent;
import models.Message;
import models.MessageAttachment;
import models.MessageRole;
import org.jspecify.annotations.Nullable;
import utils.BoundedImage;

import javax.imageio.stream.MemoryCacheImageInputStream;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.regex.Pattern;
import java.util.stream.Collectors;

/**
 * The size of each image one page of a conversation's messages shows, so the chat holds its place until the file
 * arrives. Without it a reply grows as each image lands, which moved a chat of four screenshots by a third of its view.
 * One instance serves one page, and names each image once, on the first message that shows it.
 */
public final class ChatImageSizes {

    /**
     * An image's size in pixels, as its file gives it.
     *
     * @param width  the width
     * @param height the height
     */
    public record Size(int width, int height) {}

    /**
     * Most files one page opens. A reply can name any number of images; the most one live chat held was 73, at 0.03 ms
     * to 0.25 ms each (2026-12-31).
     */
    public static final int MAX_FILES = 200;

    /**
     * How much of a file is read for its size. Some formats give it only after parts of any number and length, and a
     * chat opens no later for a file that has many.
     */
    public static final int HEADER_BYTES = 256 * 1024;

    /** As {@code frontend/utils/tool-images.ts} reads it: only the characters {@link ToolImages} names a file with. */
    private static final Pattern TOOL_IMAGE = Pattern.compile("^" + Pattern.quote(ToolImages.FILE_LINE_PREFIX)
            + "(" + ToolImages.FOLDER + "/[\\w-][\\w.-]*)]$", Pattern.MULTILINE);
    private static final Pattern SCHEME = Pattern.compile("^[a-zA-Z][a-zA-Z0-9+.-]*:");

    private final Agent agent;
    private final String filesUrl;
    private final Set<String> asked = new HashSet<>();
    private @Nullable Path workspace;

    public ChatImageSizes(Agent agent) {
        this.agent = agent;
        this.filesUrl = "/api/agents/" + agent.id + "/files/";
    }

    /**
     * The sizes of the images {@code message} shows, by the address the chat draws each from, percent-decoded. One
     * without a size here (a missing or damaged file, one outside this agent's workspace, one on the web) is left out,
     * and the chat draws it as it did before there were sizes.
     */
    public Map<String, Size> shownBy(Message message, List<MessageAttachment> attachments) {
        var sizes = new LinkedHashMap<String, Size>();
        if (message.content != null && MessageRole.ASSISTANT.value.equals(message.role)) {
            for (var src : MessageDeduplicator.embeddedImages(message.content)) {
                var file = workspaceFile(src);
                if (file != null) add(sizes, filesUrl + file, file);
            }
        } else if (message.content != null && MessageRole.TOOL.value.equals(message.role)) {
            for (var file : TOOL_IMAGE.matcher(message.content).results().map(line -> line.group(1)).toList()) {
                add(sizes, filesUrl + file, file);
            }
        }
        for (var image : attachments) {
            if (image.isImage() && image.generated && !image.deleted) {
                add(sizes, "/api/attachments/" + image.uuid, AttachmentService.workspaceRelativePath(image));
            }
        }
        return sizes;
    }

    /**
     * The file of this agent's workspace {@code src} leads to, as {@code frontend/utils/markdown-links.ts} reads it: the
     * rest of a workspace address, or a name with no address before it. Null for any other address.
     */
    private @Nullable String workspaceFile(String src) {
        var url = src.strip();
        if (url.startsWith("<") && url.endsWith(">")) url = url.substring(1, url.length() - 1);
        try {
            if (url.startsWith(filesUrl)) return decoded(url.substring(filesUrl.length()));
            if (url.startsWith("/") || url.startsWith("#") || SCHEME.matcher(url).find()) return null;
            return Arrays.stream(url.split("/")).filter(part -> !part.isEmpty()).map(ChatImageSizes::decoded)
                    .collect(Collectors.joining("/"));
        } catch (IllegalArgumentException _) {
            return null; // a stray % in the address
        }
    }

    private static String decoded(String part) {
        // The decoder is a form's, which reads a + as a space.
        return URLDecoder.decode(part.replace("+", "%2B"), StandardCharsets.UTF_8);
    }

    private void add(Map<String, Size> sizes, String url, String file) {
        if (asked.size() >= MAX_FILES || !asked.add(url)) return;
        var size = sizeOf(file);
        if (size != null) sizes.put(url, size);
    }

    private @Nullable Size sizeOf(String name) {
        try {
            if (workspace == null) workspace = WorkspaceFiles.workspacePath(agent.name);
            var path = WorkspaceFiles.acquireInWorkspace(workspace, name);
            if (!Files.isRegularFile(path)) return null;
            try (var file = Files.newInputStream(path);
                 var in = new MemoryCacheImageInputStream(new ByteArrayInputStream(file.readNBytes(HEADER_BYTES)))) {
                var size = BoundedImage.declaredSize(in);
                return size == null || size.width <= 0 || size.height <= 0 ? null : new Size(size.width, size.height);
            }
        } catch (IOException | RuntimeException _) {
            // A path the guard refuses and a damaged header both throw unchecked, and neither may keep a chat from opening.
            return null;
        }
    }
}
