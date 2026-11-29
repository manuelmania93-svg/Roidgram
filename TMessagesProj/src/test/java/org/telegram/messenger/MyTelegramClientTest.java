package org.telegram.messenger;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNull;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.Map;
import java.util.List;

import org.junit.Test;

public class MyTelegramClientTest {

    private static final String HASH = "0123456789abcdef0123456789ABCDEF";

    @Test
    public void parsesRandomHash() {
        assertEquals("abc123def", MyTelegramClient.parseRandomHash("{\"random_hash\":\"abc123def\"}"));
        assertNull(MyTelegramClient.parseRandomHash("Sorry, too many tries. Please try again later."));
    }

    @Test
    public void parsesExistingApp() {
        String html = "<div><label class=\"col-md-4 text-right control-label\"><strong>App api_id:</strong></label>"
                + "<div class=\"col-md-7\"><span class=\"form-control input-xlarge uneditable-input\" onclick=\"this.select();\"><strong>1234567</strong></span></div></div>"
                + "<div><label><strong>App api_hash:</strong></label><div><span class=\"form-control input-xlarge uneditable-input\">" + HASH + "</span></div></div>";
        MyTelegramClient.Credentials c = MyTelegramClient.parseCredentials(html);
        assertEquals(1234567, c.apiId);
        assertEquals(HASH.toLowerCase(), c.apiHash);
    }

    @Test
    public void parsesApiIdWithPlainSpan() {
        String html = "App api_id:</label><div><span class=\"x\">42</span></div> App api_hash:</label><div><span>" + HASH + "</span>";
        assertEquals(42, MyTelegramClient.parseCredentials(html).apiId);
    }

    @Test
    public void noAppYetGivesNullAndCreateHash() {
        String html = "<form id=\"app_create_form\" method=\"post\"><input type=\"hidden\" name=\"hash\" value=\"deadbeef0123\"/>"
                + "<input name=\"app_title\"/></form>";
        assertNull(MyTelegramClient.parseCredentials(html));
        assertEquals("deadbeef0123", MyTelegramClient.parseCreateHash(html));
        assertEquals("deadbeef0123", MyTelegramClient.parseCreateHash("<input value=\"deadbeef0123\" name=\"hash\">"));
    }

    @Test
    public void picksSessionCookie() {
        Map<String, List<String>> h = new HashMap<>();
        h.put("Set-Cookie", new ArrayList<>(Arrays.asList("other=1; Path=/", "stel_token=TOKEN123; Path=/; HttpOnly")));
        assertEquals("stel_token=TOKEN123", MyTelegramClient.cookieFrom(h));
        assertNull(MyTelegramClient.cookieFrom(new HashMap<>()));
    }
}
