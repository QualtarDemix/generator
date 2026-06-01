package com.generator;

/**
 * Standalone entry point: download viral videos from Bluesky and Dailymotion.
 * Run: java -cp target/generator-fat.jar com.generator.DownloadMain
 */
public class DownloadMain {
    public static void main(String[] args) throws Exception {
        Main.downloadViral();
    }
}
