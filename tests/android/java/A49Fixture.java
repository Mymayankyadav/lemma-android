import io.github.mymayankyadav.lemma.bridge.ShareIntakeAdapter;
import java.io.BufferedReader;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import org.json.JSONArray;
import org.json.JSONObject;

/** Runs the real Android adapter against the synthetic OS-L94 example supplied on standard input. */
public final class A49Fixture {
    public static void main(String[] args) throws Exception {
        var input = new BufferedReader(new InputStreamReader(System.in, StandardCharsets.UTF_8));
        JSONObject options = new JSONObject(input.readLine());
        JSONObject incoming = options.getJSONObject("incoming");
        JSONObject picker = options.getJSONObject("picker");
        JSONObject acknowledgment = options.getJSONObject("acknowledgment");
        JSONObject ref = ShareIntakeAdapter.item("attachment-1", "Chapter.pdf", "application/pdf", 2048, "share", "ready");
        JSONObject item = ShareIntakeAdapter.batch("delivery-1", new JSONArray().put(ref), 0);
        JSONObject answer = new JSONObject()
            .put("result", new JSONObject().put("items", new JSONArray().put(item)))
            .put("overflow", ShareIntakeAdapter.batch("delivery-2", new JSONArray().put(ref), 2))
            .put("denied", ShareIntakeAdapter.item("attachment-2", "Page", "application/pdf", 0, "picker", "denied"))
            .put("expired", ShareIntakeAdapter.item("attachment-3", "Page", "application/pdf", 0, "share", "expired"))
            .put("incoming", ShareIntakeAdapter.enabled(incoming) && !ShareIntakeAdapter.picker(incoming))
            .put("picker", ShareIntakeAdapter.picker(picker))
            .put("owner", ShareIntakeAdapter.permitted(acknowledgment, incoming.getString("session")))
            .put("ack", new JSONArray(ShareIntakeAdapter.acknowledged(acknowledgment)))
            .put("endpoint", ShareIntakeAdapter.ENDPOINT).put("header", ShareIntakeAdapter.HEADER);
        System.out.println(answer);
    }
}
