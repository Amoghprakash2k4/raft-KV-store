package com.projects.raftkv.sim;

/** Just enough JSON writing for the browser build ({@link LiveCluster}, the online dashboard), where Jackson cannot go. */
public final class Json {
    private final StringBuilder out = new StringBuilder();

    public Json open(char bracket) {
        comma();
        out.append(bracket);
        return this;
    }

    public Json close(char bracket) {
        out.append(bracket);
        return this;
    }

    public Json name(String name) {
        comma();
        string(name);
        out.append(':');
        return this;
    }

    public Json field(String name, long value) {
        name(name).out.append(value);
        return this;
    }

    public Json field(String name, double value) {
        name(name).out.append(value);
        return this;
    }

    public Json field(String name, boolean value) {
        name(name).out.append(value);
        return this;
    }

    public Json field(String name, String value) {
        name(name);
        if (value == null) out.append("null");
        else string(value);
        return this;
    }

    /** An array element. */
    public Json value(String value) {
        comma();
        string(value);
        return this;
    }

    /** A separator is needed after anything but an opening bracket or a name. */
    private void comma() {
        if (out.isEmpty()) return;
        char last = out.charAt(out.length() - 1);
        if (last != '{' && last != '[' && last != ':') out.append(',');
    }

    private void string(String s) {
        out.append('"');
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            if (c == '"' || c == '\\') out.append('\\').append(c);
            else if (c == '\n') out.append("\\n");
            else if (c < 0x20) out.append("\\u00").append(Character.forDigit(c >> 4, 16)).append(Character.forDigit(c & 0xf, 16));
            else out.append(c);
        }
        out.append('"');
    }

    @Override public String toString() { return out.toString(); }
}
