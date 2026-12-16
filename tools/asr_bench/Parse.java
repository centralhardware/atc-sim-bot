import atc.Airspace;
import java.io.BufferedReader;
import java.io.InputStreamReader;

/** One transmission per stdin line in, "CALLSIGN<TAB>commands" per line out, through the sim's own parser. */
public class Parse {
    public static void main(String[] args) throws Exception {
        Airspace air = Airspace.Companion.load();
        BufferedReader in = new BufferedReader(new InputStreamReader(System.in, "UTF-8"));
        String line;
        while ((line = in.readLine()) != null) {
            kotlin.Pair<String, String> split = atc.PhraseKt.splitCallsign(line, air);
            String cs = split == null ? "" : split.getFirst();
            String rest = split == null ? line : split.getSecond();
            Object cmds = atc.NluKt.parseLine(rest, air);
            System.out.println(cs + "\t" + (cmds == null ? "" : cmds.toString()));
            System.out.flush();
        }
    }
}
