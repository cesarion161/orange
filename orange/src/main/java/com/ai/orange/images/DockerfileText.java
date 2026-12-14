package com.ai.orange.images;

import java.util.ArrayList;
import java.util.List;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/** Reads a Dockerfile's instructions: continuations joined, comments dropped, heredoc bodies skipped. */
final class DockerfileText {

    /** @param name upper-cased; @param args the rest of the (joined) line */
    record Instruction(String name, String args) {}

    private static final Pattern HEREDOC = Pattern.compile("<<-?\\s*[\"']?([A-Za-z_][A-Za-z0-9_]*)[\"']?");

    private DockerfileText() {}

    static List<Instruction> parse(String text) {
        List<Instruction> out = new ArrayList<>();
        String[] lines = text.replace("\r\n", "\n").split("\n", -1);
        int i = 0;
        while (i < lines.length) {
            String line = lines[i++];
            String t = line.strip();
            if (t.isEmpty() || t.startsWith("#")) continue;
            StringBuilder joined = new StringBuilder();
            while (true) {
                String s = line.stripTrailing();
                if (s.endsWith("\\")) {
                    joined.append(s, 0, s.length() - 1).append(' ');
                    if (i >= lines.length) break;
                    line = lines[i++];
                    while (line.strip().startsWith("#") && i < lines.length) line = lines[i++];
                } else {
                    joined.append(s);
                    break;
                }
            }
            String full = joined.toString().strip();
            int sp = indexOfWhitespace(full);
            String name = (sp < 0 ? full : full.substring(0, sp)).toUpperCase(java.util.Locale.ROOT);
            String args = sp < 0 ? "" : full.substring(sp).strip();
            out.add(new Instruction(name, args));
            Matcher m = HEREDOC.matcher(args);
            List<String> delimiters = new ArrayList<>();
            while (m.find()) delimiters.add(m.group(1));
            for (String d : delimiters) {
                while (i < lines.length) {
                    String body = lines[i++];
                    if (body.strip().equals(d)) break;
                }
            }
        }
        return out;
    }

    private static int indexOfWhitespace(String s) {
        for (int k = 0; k < s.length(); k++) if (Character.isWhitespace(s.charAt(k))) return k;
        return -1;
    }
}
