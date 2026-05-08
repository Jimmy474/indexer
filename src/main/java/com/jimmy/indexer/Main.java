package com.jimmy.indexer;

public class Main {
    static void main(String[] args) throws Exception {
        IndexerConfig config = Helper.parseIndexerConfig(args);
        Helper.runIndexer(config);
    }
}
