package pocketagent.app.engine

/** Engine settings, chosen from measurements on a phone (see docs/benchmarks.md). */
object EngineFlags {
    fun forDrafter(drafter: String): List<String> = listOf("--threads", "6", "--k", "8", "--kv-k8v4", "--no-vk-decode")
}
