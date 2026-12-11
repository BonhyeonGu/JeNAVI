package jenavi.config

object OntologyProperties {
    val useTDB: Boolean
        get() = System.getenv("USE_TDB")?.toBoolean() ?: false
    val brokers: String
        get() = System.getenv("KAFKA_BROKERS") ?: "58.235.106.218:9092"
    val topic: String
        get() = System.getenv("KAFKA_TOPIC") ?: "ontology-rdf"
    val thresholdHours: Long
        get() = System.getenv("OBS_CLEAN_THRESHOLD_HOURS")?.toLongOrNull() ?: 12L

    // --- FROST MQTT ingest ---
    // 주: serverSettings는 mqtt://...:1883을 광고하지만 이는 내부값. 외부 노출 포트는 60500.
    val mqttBroker: String
        get() = System.getenv("MQTT_BROKER") ?: "tcp://aidtlab.com:60500"
    // FROST REST 베이스 (MDS 열거 → per-MDS 구독 토픽 생성에 사용)
    val frostRestBase: String
        get() = System.getenv("FROST_REST_BASE") ?: "http://aidtlab.com:60501/FROST-Server/v1.1"
    // true면 REST로 MultiDatastream을 열거해 per-MDS 토픽을 구독(권장: MDS id가 토픽에 포함됨)
    val mqttAutoDiscover: Boolean
        get() = System.getenv("MQTT_AUTO_DISCOVER")?.toBoolean() ?: true
    // 콤마로 여러 토픽 지정(autoDiscover=false일 때 사용). 기본: 모든 Observation 생성 알림.
    val mqttTopics: List<String>
        get() = (System.getenv("MQTT_TOPICS") ?: "v1.1/Observations")
            .split(",").map { it.trim() }.filter { it.isNotEmpty() }
    val mqttClientId: String
        get() = System.getenv("MQTT_CLIENT_ID") ?: "jenavi-ingest"
    val mqttUsername: String?
        get() = System.getenv("MQTT_USERNAME")?.takeIf { it.isNotBlank() }
    val mqttPassword: String?
        get() = System.getenv("MQTT_PASSWORD")?.takeIf { it.isNotBlank() }
    val mqttQos: Int
        get() = System.getenv("MQTT_QOS")?.toIntOrNull() ?: 1
}
