package com.jimmy.indexer;

public class Main {
    public static void main(String[] args) throws Exception {
        IndexerConfig config = Helper.parseIndexerConfig(args);
        Helper.runIndexer(config);
    }
}
