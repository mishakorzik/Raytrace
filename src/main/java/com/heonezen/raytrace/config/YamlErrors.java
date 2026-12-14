package com.heonezen.raytrace.config;

// Turns a config.yml that cannot be read into one message for the console: what is wrong and where, in the parser's own words
// (they name the line and show it), and for the mistakes seen most often what usually causes them. No stack trace: the file is
// what needs fixing, not the code.
public final class YamlErrors {

    private YamlErrors() {}

    public static String explain(Throwable error) {
        String text = error.getMessage() == null ? error.toString() : error.getMessage().strip();
        String hint = hint(text);
        return "config.yml cannot be read: " + text + (hint == null ? "" : System.lineSeparator() + hint);
    }

    // What usually causes a parser message, or null.
    static String hint(String text) {
        if (text.contains("expected '<document start>'")) {
            return "A line above that one is neither an option nor a comment - most often a comment that lost its '#' when an editor"
                    + " broke a long line in two. Put a '#' in front of it, or delete it.";
        }
        if (text.contains("could not find expected ':'")) {
            return "A line of that section is not 'name: value' - a comment that lost its '#', or a ':' that is missing.";
        }
        if (text.contains("expected <block end>")) {
            return "A line of that section is out of place - a comment that lost its '#', or an option indented unlike the ones"
                    + " around it.";
        }
        if (text.contains("(TAB)")) {
            return "Indent with spaces only: YAML does not allow tabs.";
        }
        if (text.contains("mapping values are not allowed here")) {
            return "Either a value holds ': ' - put that value in quotes - or a line just above is a comment that lost its '#'.";
        }
        if (text.contains("found duplicate key")) {
            return "The same option is written twice in one section - keep one of them.";
        }
        return null;
    }
}
