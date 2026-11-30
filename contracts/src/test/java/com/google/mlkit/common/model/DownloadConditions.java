package com.google.mlkit.common.model;
public class DownloadConditions {
 public boolean wifi; public static class Builder {boolean wifi;public Builder requireWifi(){wifi=true;return this;}public DownloadConditions build(){DownloadConditions d=new DownloadConditions();d.wifi=wifi;return d;}}
}