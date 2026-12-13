package com.oneul.shareroom.ai.application;

import tools.jackson.databind.node.ObjectNode;

import java.util.List;
import java.util.Map;

public interface DraftGenerator {
    ObjectNode generate(String kind, ObjectNode context, List<Map<String, Object>> sources, AiMeter meter);
}
