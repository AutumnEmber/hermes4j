package autumn.harness;

import autumn.harness.agent.AIAgent;

import java.util.Map;

//TIP To <b>Run</b> code, press <shortcut actionId="Run"/> or
// click the <icon src="AllIcons.Actions.Execute"/> icon in the gutter.
public class Hermes4J {
    public static void main(String[] args) {

//        AIAgent aiAgent = new AIAgent("https://openrouter.ai/api/v1",
//                System.getProperty("OPENROUTER_API_KEY"),
//                null,
//                null,
//                "nvidia/nemotron-3-super-120b-a12b:free",
//                true,
//                false);
        AIAgent aiAgent = new AIAgent("https://api.siliconflow.cn/v1",
                System.getProperty("SILICONFLOW_API_KEY"),
                null,
                null,
                "Qwen/Qwen3.6-35B-A3B",
                true,
                false);
        Map<String, String> stringObjectMap = aiAgent.runConversation(
                "Please help me find news about the AI field from the past week and compile it into a PDF report.", null);

        System.out.println("===========================");

        System.out.println();
        System.out.println(stringObjectMap.get("finalResponse"));
    }
}