package com.generator.model;

public class ShortScript {

    private final String title;
    private final String script;
    private final String pexelsQuery;

    public ShortScript(String title, String script, String pexelsQuery) {
        this.title       = title;
        this.script      = script;
        this.pexelsQuery = pexelsQuery;
    }

    public String getTitle()       { return title; }
    public String getScript()      { return script; }
    public String getPexelsQuery() { return pexelsQuery; }

    @Override
    public String toString() {
        return "ShortScript{title='" + title + "', pexelsQuery='" + pexelsQuery + "'}";
    }
}
