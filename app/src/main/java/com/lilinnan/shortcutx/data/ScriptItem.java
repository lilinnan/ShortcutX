package com.lilinnan.shortcutx.data;

import java.util.Collections;
import java.util.List;

public class ScriptItem {
    public String id;
    public String name;
    public String description;
    public String code;
    public boolean builtIn;
    public String sourceUrl;
    /** True when the script declares {@code // @module} — cannot run standalone, must be imported via {@code require()}. */
    public boolean isModule;
    /** True when the script declares {@code // @reentrant} — allows multiple concurrent runs of the same script. */
    public boolean allowReentrant;
    /** Packages declared via {@code // @keepAlive} / {@code // @unfreeze} for automatic framework keep-alive & restore. */
    public List<String> keepAlivePackages;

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
        ScriptStore.HeaderMeta hm = ScriptStore.parseFullHeaderMeta(code, name);
        this.isModule = hm.isModule;
        this.allowReentrant = hm.allowReentrant;
        this.keepAlivePackages = hm.keepAlivePackages == null
                ? Collections.emptyList()
                : hm.keepAlivePackages;
    }
}
