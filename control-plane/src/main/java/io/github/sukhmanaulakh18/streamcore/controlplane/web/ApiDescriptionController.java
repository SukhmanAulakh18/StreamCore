package io.github.sukhmanaulakh18.streamcore.controlplane.web;

import org.springframework.core.io.ClassPathResource;
import org.springframework.core.io.Resource;
import org.springframework.http.CacheControl;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RestController;

/**
 * The committed OpenAPI description of this version ({@code docs/api/openapi.yaml}), so that a script author can read
 * the API of the installation in front of them. Public, like the repository it comes from: it holds no data of the
 * installation. Revalidated on every use, so an upgrade is never hidden by a cache.
 */
@RestController
class ApiDescriptionController {

    private static final Resource DESCRIPTION = new ClassPathResource("api-docs/openapi.yaml");

    @GetMapping(value = "/openapi.yaml", produces = "text/yaml;charset=utf-8")
    ResponseEntity<Resource> openapi() {
        return ResponseEntity.ok().cacheControl(CacheControl.noCache()).body(DESCRIPTION);
    }
}
