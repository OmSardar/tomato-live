package tech.omslabs.tomatolive.evaluation.controller;

import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;
import jakarta.validation.Valid;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;
import tech.omslabs.tomatolive.evaluation.dto.CreateActorsRequest;
import tech.omslabs.tomatolive.evaluation.dto.CreateActorsResponse;
import tech.omslabs.tomatolive.evaluation.service.EvaluationService;

@RestController
@RequestMapping("/api/eval/actors")
@ConditionalOnProperty(name = "tomato.evaluation.enabled", havingValue = "true")
@Tag(name = "Evaluation", description = "Controlled evaluation actor provisioning (disabled by default via EVAL_ENABLED=false)")
public class EvaluationController {

    private final EvaluationService evaluationService;

    public EvaluationController(EvaluationService evaluationService) {
        this.evaluationService = evaluationService;
    }

    @PostMapping
    @Operation(summary = "Provision evaluation customers, restaurants, and riders with signed JWTs")
    public ResponseEntity<CreateActorsResponse> createActors(@Valid @RequestBody CreateActorsRequest request) {
        return ResponseEntity.ok(evaluationService.createActors(request));
    }
}
