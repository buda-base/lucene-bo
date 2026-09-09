package io.bdrc.lucene.bo.tools;

import java.io.BufferedReader;
import java.io.BufferedWriter;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.OutputStreamWriter;
import java.io.Reader;
import java.io.StringReader;
import java.io.Writer;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Paths;
import java.util.Base64;
import java.util.LinkedHashSet;
import java.util.Set;

import org.apache.lucene.analysis.Analyzer;
import org.apache.lucene.analysis.CharArraySet;
import org.apache.lucene.analysis.TokenStream;
import org.apache.lucene.analysis.Tokenizer;
import org.apache.lucene.analysis.core.FlattenGraphFilter;
import org.apache.lucene.analysis.core.StopFilter;
import org.apache.lucene.analysis.minhash.MinHashFilter;
import org.apache.lucene.analysis.shingle.ShingleFilter;
import org.apache.lucene.analysis.synonym.SolrSynonymParser;
import org.apache.lucene.analysis.synonym.SynonymGraphFilter;
import org.apache.lucene.analysis.synonym.SynonymMap;
import org.apache.lucene.analysis.tokenattributes.CharTermAttribute;

import io.bdrc.lucene.bo.PaBaFilter;
import io.bdrc.lucene.bo.TibAffixedFilter;
import io.bdrc.lucene.bo.TibCharFilter;
import io.bdrc.lucene.bo.TibSyllableTokenizer;
import io.bdrc.lucene.bo.YiTokenFilter;
import io.bdrc.lucene.bo.TibPattFilter.ReorderFilter;
import io.bdrc.lucene.bo.TibPattFilter.SktFilter1;
import io.bdrc.lucene.bo.TibPattFilter.SktFilter2;
import io.bdrc.lucene.bo.TibPattFilter.SktFilter3;
import io.bdrc.lucene.bo.TibPattFilter.SktFilter4;
import io.bdrc.lucene.bo.TibPattFilter.MergedSylFilter1;
import io.bdrc.lucene.bo.TibPattFilter.MergedSylFilter2;
import io.bdrc.lucene.bo.TibPattFilter.MergedSylFilter3;
import io.bdrc.lucene.bo.TibPattFilter.MergedSylFilter4;
import io.bdrc.lucene.bo.phonetics.StandardTibetanPhoneticFilter;

/**
 * Standalone, OpenSearch-free MinHash engine that reproduces the {@code bec_texts}
 * {@code text_bo.min_hash_lenient} analysis chain using the exact same Lucene +
 * lucene-bo classes OpenSearch wraps. Reads records, emits the distinct 512-bucket
 * MinHash signature per record so a downstream process can compute set-Jaccard /
 * containment identically to {@code scripts/dedup/neighbors.py}.
 *
 * <p>IO framing (delimiter-safe, no JSON dependency): each input line is
 * {@code <id>\t<base64(UTF-8 text)>}. Each output line is
 * {@code <id>\t<space-joined signature tokens>} (each token = a URL-safe base64 of
 * the UTF-16BE code units of one distinct MinHash term; opaque + ASCII + lossless,
 * used only for set membership downstream). Empty-signature docs emit an empty
 * field after the tab.
 *
 * <p>Default chain is a byte-for-byte reproduction of the {@code tibetan-lenient-minhash}
 * analyzer (char_filter {@code tibetan-lenient} + tokenizer {@code tibetan-default} +
 * filters), i.e. exactly what {@code io.bdrc.opensearch.Tibetan*Factory} build:
 * <pre>
 *  char_filter tibetan-lenient (lenient=true, input_method=null, keep_shad=false):
 *      ReorderFilter -&gt; TibCharFilter(lenient=true, oldtib=true)
 *      -&gt; SktFilter1..4 -&gt; MergedSylFilter1..4
 *  tokenizer tibetan-default: TibSyllableTokenizer(splitNonStandard=true, keepShad=false)
 *  filter tibetan-lenient (remove_affixes=true, normalize_paba=true, remove_yi=default(true)):
 *      TibAffixedFilter(convertOldTib=true) -&gt; YiTokenFilter -&gt; PaBaFilter
 *  filter tibetan-synonyms: SynonymGraphFilter (+ FlattenGraphFilter)
 *  filter tibetan_stop_words_filter: StopFilter(["འི","འིས","ཡིས"])
 *  filter 5_shingle: ShingleFilter(5,5, unigrams=false, filler="")
 *  filter tibetan_minhash_filter: MinHashFilter(hashCount=1, buckets=512, hashSetSize=1, rotation=true)
 * </pre>
 * Flags toggle each stage so alternative "flavors" can be swept.
 */
public final class MinHashCli {

    // ---- config (defaults mirror doc/mappings_bec_texts.json) ----
    boolean lenient = true;   // rich lenient char-filter chain + TibCharFilter lenient
    boolean affix = true;     // TibAffixedFilter(true) + YiTokenFilter (remove_yi defaults to remove_affixes)
    boolean paba = true;
    boolean synonyms = true;
    boolean stop = true;
    boolean phonetic = false; // flavor: StandardTibetanPhoneticFilter after paba
    int shingle = 5;
    int hashCount = 1;
    int buckets = 512;
    int hashSetSize = 1;
    boolean withRotation = true;
    String synonymsPath = null;
    String inPath = null;
    String outPath = null;
    String emit = "sig"; // sig | tokens

    // Stopwords from the mapping's tibetan_stop_words_filter.
    static final String[] STOPWORDS = {"འི", "འིས", "ཡིས"};

    SynonymMap synMap = null;

    public static void main(String[] args) throws Exception {
        MinHashCli cli = new MinHashCli();
        cli.parseArgs(args);
        cli.run();
    }

    void parseArgs(String[] args) {
        for (int i = 0; i < args.length; i++) {
            String a = args[i];
            switch (a) {
                case "--in": inPath = args[++i]; break;
                case "--out": outPath = args[++i]; break;
                case "--synonyms": synonymsPath = args[++i]; break;
                case "--shingle": shingle = Integer.parseInt(args[++i]); break;
                case "--buckets": buckets = Integer.parseInt(args[++i]); break;
                case "--hash-count": hashCount = Integer.parseInt(args[++i]); break;
                case "--hash-set-size": hashSetSize = Integer.parseInt(args[++i]); break;
                case "--emit": emit = args[++i]; break;
                case "--no-lenient": lenient = false; break;
                case "--no-affix": affix = false; break;
                case "--no-paba": paba = false; break;
                case "--no-synonyms": synonyms = false; break;
                case "--no-stop": stop = false; break;
                case "--no-rotation": withRotation = false; break;
                case "--phonetic": phonetic = true; break;
                default:
                    System.err.println("unknown arg: " + a);
                    System.exit(2);
            }
        }
        if (synonyms && synonymsPath == null) {
            // no synonyms file supplied -> disable rather than silently differ
            synonyms = false;
        }
    }

    void run() throws Exception {
        // lucene-bo trie loader prints progress to System.out; keep result stdout clean
        // by capturing the real stdout for results and routing all library noise to stderr.
        final java.io.PrintStream realOut = System.out;
        System.setOut(System.err);

        if (synonyms) {
            synMap = buildSynonyms(synonymsPath);
        }
        CharArraySet stopSet = StopFilter.makeStopSet(java.util.Arrays.asList(STOPWORDS), false);

        Reader inR = (inPath == null)
                ? new InputStreamReader(System.in, StandardCharsets.UTF_8)
                : Files.newBufferedReader(Paths.get(inPath), StandardCharsets.UTF_8);
        Writer outW = (outPath == null)
                ? new OutputStreamWriter(realOut, StandardCharsets.UTF_8)
                : Files.newBufferedWriter(Paths.get(outPath), StandardCharsets.UTF_8);

        try (BufferedReader br = new BufferedReader(inR);
             BufferedWriter bw = new BufferedWriter(outW)) {
            String line;
            long n = 0;
            long failures = 0;
            while ((line = br.readLine()) != null) {
                if (line.isEmpty()) continue;
                int tab = line.indexOf('\t');
                String id, text;
                if (tab < 0) { id = line; text = ""; }
                else {
                    id = line.substring(0, tab);
                    String b64 = line.substring(tab + 1);
                    text = b64.isEmpty() ? "" : new String(Base64.getDecoder().decode(b64), StandardCharsets.UTF_8);
                }
                Set<String> sig;
                try {
                    sig = analyze(text, stopSet);
                } catch (Throwable t) {
                    // One bad document must not abort the whole batch. Emit an
                    // empty signature and keep going; report the count at the end.
                    failures++;
                    System.err.println("WARN analyze failed for id=" + id + " (len=" + text.length()
                            + "): " + t);
                    sig = java.util.Collections.emptySet();
                }
                bw.write(id);
                bw.write('\t');
                bw.write(String.join(" ", sig));
                bw.write('\n');
                if ((++n % 2000) == 0) { System.err.println("..." + n + " docs"); bw.flush(); }
            }
            bw.flush();
            System.err.println("done: " + n + " docs, " + failures + " analyze failures");
        }
    }

    /** Build the configured token stream for one document and collect its distinct terminal tokens. */
    Set<String> analyze(String text, CharArraySet stopSet) throws Exception {
        Set<String> out = new LinkedHashSet<>();
        if (text == null || text.isEmpty()) return out;

        // ---- char_filter tibetan-lenient (Reorder -> TibCharFilter(true,true) -> Skt1..4 -> MergedSyl1..4) ----
        Reader reader = new StringReader(text);
        reader = new ReorderFilter(reader);
        reader = new TibCharFilter(reader, lenient, lenient);
        if (lenient) {
            reader = new SktFilter1(reader);
            reader = new SktFilter2(reader);
            reader = new SktFilter3(reader);
            reader = new SktFilter4(reader);
            reader = new MergedSylFilter1(reader);
            reader = new MergedSylFilter2(reader);
            reader = new MergedSylFilter3(reader);
            reader = new MergedSylFilter4(reader);
        }

        // ---- tokenizer tibetan-default: TibSyllableTokenizer(splitNonStandard=true, keepShad=false) ----
        TibSyllableTokenizer tok = new TibSyllableTokenizer(true, false);
        tok.setReader(reader);
        TokenStream ts = tok;

        // ---- filter tibetan-lenient: TibAffixedFilter(true) -> YiTokenFilter -> PaBaFilter ----
        if (affix) {
            ts = new TibAffixedFilter(ts, true);
            ts = new YiTokenFilter(ts);
        }
        if (paba) ts = new PaBaFilter(ts);
        if (phonetic) ts = new StandardTibetanPhoneticFilter(ts);
        if (synonyms && synMap != null) {
            ts = new SynonymGraphFilter(ts, synMap, true);
            ts = new FlattenGraphFilter(ts);
        }
        if (stop) ts = new StopFilter(ts, stopSet);

        if ("tokens".equals(emit)) {
            CharTermAttribute t = ts.addAttribute(CharTermAttribute.class);
            ts.reset();
            while (ts.incrementToken()) out.add(serialize(t));
            ts.end();
            ts.close();
            return out;
        }

        ShingleFilter sh = new ShingleFilter(ts, shingle, shingle);
        sh.setOutputUnigrams(false);
        sh.setFillerToken("");
        TokenStream mh = new MinHashFilter(sh, hashCount, buckets, hashSetSize, withRotation);
        CharTermAttribute term = mh.addAttribute(CharTermAttribute.class);
        mh.reset();
        while (mh.incrementToken()) out.add(serialize(term));
        mh.end();
        mh.close();
        return out;
    }

    /** Lossless, ASCII-safe serialization of a token's UTF-16 code units. */
    static String serialize(CharTermAttribute t) {
        int len = t.length();
        byte[] b = new byte[len * 2];
        char[] buf = t.buffer();
        for (int i = 0; i < len; i++) {
            b[i * 2] = (byte) (buf[i] >> 8);
            b[i * 2 + 1] = (byte) (buf[i] & 0xff);
        }
        return Base64.getUrlEncoder().withoutPadding().encodeToString(b);
    }

    SynonymMap buildSynonyms(String path) throws Exception {
        // Parse the flattened Solr-format synonyms; entries are analyzed with the
        // same char-filter + word-tokenizer + affix/paba chain the text uses, so
        // multi-syllable source phrases match the token stream.
        Analyzer synAnalyzer = new Analyzer() {
            @Override
            protected Reader initReader(String fieldName, Reader reader) {
                // Full lenient char chain: Reorder -> TibCharFilter(true,true) -> Skt1..4 -> MergedSyl1..4
                Reader r = reader;
                r = new ReorderFilter(r);
                r = new TibCharFilter(r, true, true);
                r = new SktFilter1(r);
                r = new SktFilter2(r);
                r = new SktFilter3(r);
                r = new SktFilter4(r);
                r = new MergedSylFilter1(r);
                r = new MergedSylFilter2(r);
                r = new MergedSylFilter3(r);
                r = new MergedSylFilter4(r);
                return super.initReader(fieldName, r);
            }
            @Override
            protected TokenStreamComponents createComponents(String fieldName) {
                Tokenizer tokenizer = new TibSyllableTokenizer(true, false);
                TokenStream f = new TibAffixedFilter(tokenizer, true);
                f = new YiTokenFilter(f);
                TokenStream pabaFilter = new PaBaFilter(f);
                return new TokenStreamComponents(tokenizer, pabaFilter);
            }
        };
        // Pre-filter: SolrSynonymParser hard-fails if any side analyzes to zero
        // tokens (e.g. Tibetan-digit targets the word tokenizer drops). Keep only
        // rules whose every side survives — those are exactly the ones that could
        // ever fire in the real stream, so this matches deployed behaviour and is
        // robust to resource drift.
        StringBuilder clean = new StringBuilder();
        int kept = 0, dropped = 0;
        for (String raw : Files.readAllLines(Paths.get(path), StandardCharsets.UTF_8)) {
            String line = raw.trim();
            if (line.isEmpty() || line.startsWith("#")) continue;
            String[] sides;
            String target;
            java.util.List<String> sources = new java.util.ArrayList<>();
            if (line.contains("=>")) {
                String[] lr = line.split("=>", 2);
                for (String s : lr[0].split(",")) if (!s.trim().isEmpty()) sources.add(s.trim());
                target = lr[1].trim();
            } else {
                String[] parts = line.split(",");
                if (parts.length < 2) continue;
                for (int i = 0; i < parts.length - 1; i++) if (!parts[i].trim().isEmpty()) sources.add(parts[i].trim());
                target = parts[parts.length - 1].trim();
            }
            boolean ok = survives(synAnalyzer, target);
            for (String s : sources) ok = ok && survives(synAnalyzer, s);
            if (ok && !sources.isEmpty()) {
                clean.append(String.join(", ", sources)).append(" => ").append(target).append('\n');
                kept++;
            } else {
                dropped++;
            }
        }
        System.err.println("synonyms: kept " + kept + " rules, dropped " + dropped + " (side eliminated by analyzer)");
        SolrSynonymParser parser = new SolrSynonymParser(true, true, synAnalyzer);
        parser.parse(new StringReader(clean.toString()));
        SynonymMap m = parser.build();
        synAnalyzer.close();
        return m;
    }

    static boolean survives(Analyzer a, String text) {
        if (text == null || text.isEmpty()) return false;
        try (TokenStream ts = a.tokenStream("f", text)) {
            CharTermAttribute t = ts.addAttribute(CharTermAttribute.class);
            ts.reset();
            boolean any = ts.incrementToken();
            ts.end();
            return any;
        } catch (Exception e) {
            return false;
        }
    }

    static InputStream stdin() { return System.in; }
}
