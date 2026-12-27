import com.sun.net.httpserver.HttpServer;
import okhttp3.OkHttpClient;
import org.apache.tika.exception.TikaException;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import play.test.UnitTest;
import tools.scrape.SitemapSeeder;
import utils.DocumentText;
import utils.RobotsCache;
import utils.TikaHolder;

import javax.xml.parsers.DocumentBuilderFactory;

import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Queue;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.stream.Collectors;
import java.util.stream.IntStream;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;

/**
 * JClaw gives XML it did not write to two libraries: Tika, for a document an agent reads, and crawler-commons, for a
 * site's sitemap. XML can ask its parser to read a local file, call an address or grow one entity without end. Both
 * libraries refuse, and nothing else would notice a version that stopped (JF-1633).
 */
class HostileXmlTest extends UnitTest {

    private static final String SECRET = "canary-7f3a91";
    private static final String HOST = "https://hostile-xml.test";

    @TempDir
    Path folder;

    private final Queue<String> called = new ConcurrentLinkedQueue<>();
    private HttpServer server;
    /** Names a DTD at the address, and entities that read the file and call the address. */
    private String doctype;
    /** What asks a parser for both, by those entities and by an XInclude. */
    private String asks;

    @BeforeEach
    void aSecretFileAndAnAddressThatNotesItsCalls() throws Exception {
        server = HttpServer.create(new InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0);
        server.createContext("/", exchange -> {
            called.add(exchange.getRequestURI().getPath());
            exchange.sendResponseHeaders(200, -1);
            exchange.close();
        });
        server.start();
        var address = "http://127.0.0.1:" + server.getAddress().getPort();
        var secret = Files.writeString(folder.resolve("secret.txt"), SECRET).toUri();
        doctype = """
                <!DOCTYPE r SYSTEM "%s/dtd" [<!ENTITY file SYSTEM "%s"><!ENTITY net SYSTEM "%s/entity">]>
                """.formatted(address, secret, address);
        asks = "&file;&net;<xi:include xmlns:xi=\"http://www.w3.org/2001/XInclude\" parse=\"text\" href=\"" + secret + "\"/>";
        RobotsCache.resetForTest();
    }

    @AfterEach
    void stop() {
        server.stop(0);
        RobotsCache.resetForTest();
    }

    /** Without this, a test below could pass because its XML asks for nothing. */
    @Test
    void aParserLeftOpenReadsTheFileAndCallsTheAddress() throws Exception {
        var open = DocumentBuilderFactory.newInstance();
        open.setNamespaceAware(true);
        open.setXIncludeAware(true);

        var read = open.newDocumentBuilder().parse(write("open.xml", xml("ordinary")).toFile());

        assertEquals("ordinary" + SECRET + SECRET, read.getDocumentElement().getTextContent().strip());
        assertEquals(List.of("/dtd", "/entity"), List.copyOf(called));
    }

    @Test
    void aDocumentAnAgentReadsGetsNoFileAndCallsNoAddress() throws Exception {
        var svg = "<svg xmlns=\"http://www.w3.org/2000/svg\"><text>ordinary" + asks + "</text></svg>";

        assertEquals("ordinary", text(write("a.xml", xml("ordinary"))));
        assertEquals("ordinary", text(write("a.svg", doctype + svg)));
        assertEquals("ordinary", text(docx("plain.docx", "", "ordinary")));
        assertEquals("ordinary", text(docx("asks.docx", doctype, "ordinary" + asks)));
        assertEquals(List.of(), List.copyOf(called));
    }

    @Test
    void aSitemapGetsNoFileAndCallsNoAddress() {
        assertEquals(List.of(URI.create(HOST + "/ordinary")), seeds("", "ordinary"));
        assertEquals(List.of(), seeds(doctype, "ordinary" + asks));
        assertEquals(List.of(), List.copyOf(called));
    }

    @Test
    void anEntityThatGrowsIsRefused() throws Exception {
        // A million copies: far past any parser's limit, and harmless to this JVM should one lift it.
        var grows = IntStream.rangeClosed(1, 6)
                .mapToObj(i -> "<!ENTITY e%d \"%s\">".formatted(i, ("&e" + (i - 1) + ";").repeat(10)))
                .collect(Collectors.joining("", "<!DOCTYPE r [<!ENTITY e0 \"x\">", "]>"));
        var document = write("grows.xml", grows + "<r>&e6;</r>");

        assertThrows(TikaException.class, () -> text(document));
        assertEquals(List.of(), seeds(grows, "&e6;"));
    }

    private String xml(String text) {
        return doctype + "<r>" + text + asks + "</r>";
    }

    private Path write(String name, String content) throws Exception {
        return Files.writeString(folder.resolve(name), "<?xml version=\"1.0\"?>" + content);
    }

    private static String text(Path document) throws Exception {
        return DocumentText.extract(document, TikaHolder.PARSER, DocumentText.withoutOcr()).text().strip();
    }

    private Path docx(String name, String doctype, String text) throws Exception {
        var parts = new LinkedHashMap<String, String>();
        parts.put("[Content_Types].xml", """
                <Types xmlns="http://schemas.openxmlformats.org/package/2006/content-types">\
                <Default Extension="rels" ContentType="application/vnd.openxmlformats-package.relationships+xml"/>\
                <Override PartName="/word/document.xml" \
                ContentType="application/vnd.openxmlformats-officedocument.wordprocessingml.document.main+xml"/></Types>""");
        parts.put("_rels/.rels", """
                <Relationships xmlns="http://schemas.openxmlformats.org/package/2006/relationships">\
                <Relationship Id="r1" Target="word/document.xml" \
                Type="http://schemas.openxmlformats.org/officeDocument/2006/relationships/officeDocument"/></Relationships>""");
        parts.put("word/document.xml", doctype + """
                <w:document xmlns:w="http://schemas.openxmlformats.org/wordprocessingml/2006/main">\
                <w:body><w:p><w:r><w:t>%s</w:t></w:r></w:p></w:body></w:document>""".formatted(text));
        var file = folder.resolve(name);
        try (var zip = new ZipOutputStream(Files.newOutputStream(file))) {
            for (var part : parts.entrySet()) {
                zip.putNextEntry(new ZipEntry(part.getKey()));
                zip.write(("<?xml version=\"1.0\"?>" + part.getValue()).getBytes(StandardCharsets.UTF_8));
                zip.closeEntry();
            }
        }
        return file;
    }

    /** The pages a crawl of {@link #HOST} starts from when its sitemap names one, at {@code path}. */
    private static List<URI> seeds(String doctype, String path) {
        var site = new SitemapSeederTest.RouteInterceptor();
        site.put(HOST + "/robots.txt", "User-agent: *\nAllow: /\nSitemap: " + HOST + "/sitemap.xml\n", "text/plain");
        site.put(HOST + "/sitemap.xml", "<?xml version=\"1.0\"?>" + doctype
                + "<urlset xmlns=\"http://www.sitemaps.org/schemas/sitemap/0.9\"><url><loc>" + HOST + "/" + path
                + "</loc></url></urlset>", "application/xml");
        RobotsCache.resetForTest();
        return SitemapSeeder.seedsFor(URI.create(HOST + "/"), new OkHttpClient.Builder().addInterceptor(site).build(),
                new RobotsCache.Identity("JClaw-test", "jclaw-test"), _ -> true);
    }
}
