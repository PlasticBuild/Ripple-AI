package com.google.mlkit.nl.translate;
import com.google.mlkit.common.model.RemoteModel;
public class TranslateRemoteModel extends RemoteModel {
 private String language;public String getLanguage(){return language;}
 public static class Builder {private String language;public Builder(String value){language=value;}public TranslateRemoteModel build(){TranslateRemoteModel m=new TranslateRemoteModel();m.language=language;return m;}}
}