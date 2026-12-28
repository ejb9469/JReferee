package parsing.backstabbr;

import io.json.JsonReader;
import parsing.ParseException;

import javax.swing.text.MutableAttributeSet;
import javax.swing.text.html.HTML;
import javax.swing.text.html.HTMLEditorKit;
import javax.swing.text.html.parser.ParserDelegator;
import java.io.IOException;
import java.io.StringReader;
import java.util.*;
import java.util.regex.Pattern;

/** Extracts public page data without executing scripts. */
final class BackstabbrPage {

    private static final Pattern SCRIPT = Pattern.compile(
            "<script\\b[^>]*>(.*?)</script\\s*>", Pattern.CASE_INSENSITIVE | Pattern.DOTALL);
    private static final Pattern VARIABLE = Pattern.compile(
            "(?m)^\\s*(?:var|let|const)\\s+(unitsByPlayer|territories|orders|stage)\\s*=\\s*");

    final Map<String, Object> variables = new LinkedHashMap<>();
    final List<String> links = new ArrayList<>();
    final StringBuilder season = new StringBuilder();
    final StringBuilder title = new StringBuilder();

    BackstabbrPage(String html) {
        Objects.requireNonNull(html, "html");
        var scripts = SCRIPT.matcher(html);
        while (scripts.find()) {
            String script = scripts.group(1);
            var assignments = VARIABLE.matcher(script);
            int offset = 0;
            while (assignments.find(offset)) {
                String name = assignments.group(1);
                int end = valueEnd(script, assignments.end());
                if (variables.containsKey(name))
                    throw new ParseException(name, "Duplicate page variable");
                variables.put(name, JsonReader.read(script.substring(assignments.end(), end)));
                offset = end + 1;
            }
        }
        try {
            new ParserDelegator().parse(new StringReader(html), new HTMLEditorKit.ParserCallback() {
                private boolean inSeason;
                private boolean inTitle;

                @Override
                public void handleStartTag(HTML.Tag tag, MutableAttributeSet attributes, int position) {
                    if (tag == HTML.Tag.A) {
                        inSeason = "history_current_season".equals(attributes.getAttribute(HTML.Attribute.ID));
                        Object href = attributes.getAttribute(HTML.Attribute.HREF);
                        if (href != null)
                            links.add(href.toString());
                    }
                    if (tag == HTML.Tag.TITLE)
                        inTitle = true;
                }

                @Override
                public void handleEndTag(HTML.Tag tag, int position) {
                    if (tag == HTML.Tag.A)
                        inSeason = false;
                    if (tag == HTML.Tag.TITLE)
                        inTitle = false;
                }

                @Override
                public void handleText(char[] text, int position) {
                    if (inSeason)
                        season.append(text).append(' ');
                    if (inTitle)
                        title.append(text);
                }
            }, true);
        } catch (IOException exception) {
            throw new IllegalStateException("Unable to read Backstabbr page text", exception);
        }
    }

    private static int valueEnd(String script, int start) {
        boolean quoted = false;
        boolean escaped = false;
        for (int index = start; index < script.length(); index++) {
            char character = script.charAt(index);
            if (quoted) {
                if (escaped)
                    escaped = false;
                else if (character == '\\')
                    escaped = true;
                else if (character == '"')
                    quoted = false;
            } else if (character == '"') {
                quoted = true;
            } else if (character == ';') {
                return index;
            }
        }
        throw new ParseException("Missing semicolon after Backstabbr page variable");
    }
}
