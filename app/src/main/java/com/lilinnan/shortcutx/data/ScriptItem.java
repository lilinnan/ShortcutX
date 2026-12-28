package com.lilinnan.shortcutx.data;

public class ScriptItem {
    public String id;
    public String name;
    public String description;
    public String code;
    public boolean builtIn;
    public String sourceUrl;

    public ScriptItem(String id, String name, String description, String code, boolean builtIn) {
        this(id, name, description, code, builtIn, "");
    }

    public ScriptItem(String id, String name, String description, String code, boolean builtIn, String sourceUrl) {
        this.id = id;
        this.name = name;
        this.description = description;
        this.code = code;
        this.builtIn = builtIn;
        this.sourceUrl = sourceUrl == null ? "" : sourceUrl;
    }
}
