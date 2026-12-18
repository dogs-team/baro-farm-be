import co.elastic.clients.elasticsearch.ElasticsearchClient;
import com.barofarm.ai.ingredient.service.IngredientAliases;
import com.barofarm.ai.recipe.document.RecipeDocument;
import com.barofarm.ai.recipe.repository.RecipeRepository;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.io.BufferedReader;
import java.io.InputStreamReader;
import java.util.List;
import org.springframework.data.elasticsearch.client.elc.ElasticsearchTemplate;

public class RankingProbe {
    record Input(List<String> cart, List<String> excluded, List<String> required, String preference) { }
    public static void main(String[] args) throws Exception {
        var mapper = new ObjectMapper();
        var in = new BufferedReader(new InputStreamReader(System.in));
        List<List<String>> groups = mapper.readValue(in.readLine(), new TypeReference<>() {});
        var aliases = new IngredientAliases(2, groups);
        var http = org.elasticsearch.client.RestClient.builder(new org.apache.http.HttpHost("127.0.0.1", 19200)).build();
        try (var transport = new co.elastic.clients.transport.rest_client.RestClientTransport(http,
                new co.elastic.clients.json.jackson.JacksonJsonpMapper())) {
            var client = new ElasticsearchClient(transport);
            var repo = new RecipeRepository(new ElasticsearchTemplate(client));
            String line;
            while ((line = in.readLine()) != null) {
                var x = mapper.readValue(line, Input.class);
                var ids = repo.searchPublic(x.cart(), x.excluded(), x.required(), aliases, x.preference())
                    .stream().map(RecipeDocument::recipeId).toList();
                System.out.println("DATA " + mapper.writeValueAsString(ids));
            }
        }
    }
}
