package com.api.discovery.graph;

import lombok.Builder;
import lombok.Value;

@Value
@Builder
public class VectorSearchHit {
  String documentId;
  String type;
  String apiName;
  String apiVersion;
  String method;
  String path;
  String summary;
  String text;
  double similarityScore;
}
