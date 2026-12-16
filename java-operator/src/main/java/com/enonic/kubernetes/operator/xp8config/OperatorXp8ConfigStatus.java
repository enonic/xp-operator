package com.enonic.kubernetes.operator.xp8config;

import com.enonic.kubernetes.crd.v1.Xp8Config;
import com.enonic.kubernetes.crd.v1.Xp8ConfigStatus;
import com.enonic.kubernetes.kubernetes.Clients;
import com.enonic.kubernetes.kubernetes.Informers;
import com.enonic.kubernetes.kubernetes.Searchers;
import com.enonic.kubernetes.kubernetes.commands.K8sLogHelper;
import com.enonic.kubernetes.operator.helpers.InformerEventHandler;
import io.fabric8.kubernetes.api.model.ConfigMap;
import io.fabric8.kubernetes.api.model.Pod;
import io.fabric8.kubernetes.client.informers.ResourceEventHandler;
import com.enonic.kubernetes.operator.Operator;
import io.micronaut.context.annotation.Value;
import io.micronaut.context.event.ApplicationEventListener;
import io.micronaut.runtime.server.event.ServerStartupEvent;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import jakarta.inject.Inject;
import jakarta.inject.Singleton;
import java.util.*;
import java.util.concurrent.ConcurrentHashMap;
import java.util.stream.Collectors;

import static com.enonic.kubernetes.kubernetes.Predicates.*;

@Singleton
public class OperatorXp8ConfigStatus extends InformerEventHandler<Pod> implements ApplicationEventListener<ServerStartupEvent> {
    private static final Logger LOG = LoggerFactory.getLogger(OperatorXp8ConfigStatus.class);

    @Value("${operator.charts.values.annotationKeys.configMapUpdated}")
    String configMapUpdatedAnnotation;

    @Value("${operator.charts.values.annotationKeys.podConfigReloaded}")
    String podConfigReloadedAnnotation;

    @Value("${operator.charts.values.labelKeys.nodeGroup}")
    String nodeGroupLabel;

    @Value("${operator.charts.values.allNodesKey}")
    String allNodesKey;

    @Inject
    Clients clients;

    @Inject
    Operator operator;

    @Inject
    Searchers searchers;

    @Inject
    Informers informers;

    private static final Map<String, Object> NAMESPACE_LOGS = new ConcurrentHashMap<>();

    @Override
    public void onApplicationEvent(ServerStartupEvent event) {
        listen(informers.podInformer());
        operator.listen(informers.configMapInformer(), new ConfigMapUpdates());
    }

    // A node group's ConfigMap changes before its pods reload it, and nothing about the pods changes until they do:
    // without this, a config whose ConfigMap changed would stay READY until the reload.
    private final class ConfigMapUpdates implements ResourceEventHandler<ConfigMap> {
        @Override
        public void onAdd(ConfigMap cm) {
            // Do nothing: a new ConfigMap has no lastUpdated yet
        }

        @Override
        public void onUpdate(ConfigMap oldCm, ConfigMap newCm) {
            if (isEnonicManaged().test(newCm) && !Objects.equals(lastUpdatedOf(oldCm), lastUpdatedOf(newCm))) {
                handleNamespace(newCm.getMetadata().getNamespace());
            }
        }

        @Override
        public void onDelete(ConfigMap cm, boolean deletedFinalStateUnknown) {
            // Do nothing
        }
    }

    private String lastUpdatedOf(ConfigMap cm) {
        return cm.getMetadata().getAnnotations() == null ? null : cm.getMetadata().getAnnotations().get(configMapUpdatedAnnotation);
    }

    @Override
    public void onNewAdd(Pod newPod) {
        handle(newPod);
    }

    @Override
    public void onUpdate(Pod oldPod, Pod newPod) {
        if(Objects.equals( oldPod, newPod )) {
            return;
        }

        handle(newPod);
    }

    @Override
    public void onDelete(Pod pod, boolean b) {
        // Do nothing
    }

    private void handle(Pod pod) {
        if (!isEnonicManaged().test(pod)) {
            return;
        }

        handleNamespace(pod.getMetadata().getNamespace());
    }

    private void handleNamespace(String namespace) {
        final Object lock = NAMESPACE_LOGS.computeIfAbsent(namespace, ns -> new Object());

        synchronized (lock) {
            handle(namespace);
        }
    }

    private void handle(String namespace) {
        List<ConfigMap> nodeGroupConfigMaps = searchers.configMap().stream()
                .filter(cm -> namespace.equals(cm.getMetadata().getNamespace()))
                .filter(isEnonicManaged())
                .filter(hasLabel(nodeGroupLabel))
                .collect(Collectors.toList());

        List<Pod> allPods = searchers.pod().stream()
                .filter(p -> namespace.equals(p.getMetadata().getNamespace()))
                .filter(isEnonicManaged())
                .collect(Collectors.toList());

        searchers.xp8Config().stream()
                .filter(cfg -> namespace.equals(cfg.getMetadata().getNamespace()))
                .forEach(config -> notLoaded(config, nodeGroupConfigMaps, allPods).ifPresent(notLoaded -> {
                    if (notLoaded.isEmpty()) {
                        markReady(config);
                    } else {
                        markPending(config, notLoaded);
                    }
                }));
    }

    Optional<List<Pod>> notLoaded(final Xp8Config config, final List<ConfigMap> nodeGroupConfigMaps, final List<Pod> pods) {
        final String nodeGroup = config.getSpec().getNodeGroup();
        final boolean allNodes = nodeGroup.equals(allNodesKey);

        final List<Pod> notLoaded = new ArrayList<>();
        boolean tracked = false;
        for (ConfigMap cm : nodeGroupConfigMaps) {
            final String cmNodeGroup = cm.getMetadata().getLabels().get(nodeGroupLabel);
            final String updatedAt = getLastUpdatedTimestamp(cm);
            if ((!allNodes && !nodeGroup.equals(cmNodeGroup)) || updatedAt == null) {
                continue;
            }
            tracked = true;
            pods.stream()
                    .filter(matchLabel(nodeGroupLabel, cmNodeGroup))
                    .filter(p -> {
                        Map<String, String> annotations = Optional.ofNullable(p.getMetadata().getAnnotations()).orElse(Collections.emptyMap());
                        String reloadedAt = annotations.get(podConfigReloadedAnnotation);
                        return reloadedAt == null || reloadedAt.compareTo(updatedAt) < 0;
                    })
                    .forEach(notLoaded::add);
        }
        return tracked ? Optional.of(notLoaded) : Optional.empty();
    }

    private String getLastUpdatedTimestamp(ConfigMap cm) {
        return Optional.ofNullable(cm.getMetadata().getAnnotations())
                .map(a -> a.get(configMapUpdatedAnnotation))
                .orElse(null);
    }

    void markReady(final Xp8Config xp8Config) {
        if(xp8Config.getStatus() != null && xp8Config.getStatus().getState() == Xp8ConfigStatus.State.READY) {
            return;
        }
        LOG.debug("markReady Xp8Config: {} in {}", xp8Config.getMetadata().getName(), xp8Config.getMetadata().getNamespace());

        K8sLogHelper.logEdit(clients.xp8Configs()
                .inNamespace(xp8Config.getMetadata().getNamespace())
                .withName(xp8Config.getMetadata().getName()), c -> {
                    Xp8ConfigStatus status = new Xp8ConfigStatus();
                    status.setState(Xp8ConfigStatus.State.READY);
                    status.setMessage("OK");
                    c.setStatus(status);
                    return c;
                });
    }

    void markPending(final Xp8Config xp8Config, final List<Pod> notUpdatedPods) {
        if(xp8Config.getStatus() != null && xp8Config.getStatus().getState() == Xp8ConfigStatus.State.PENDING) {
            return;
        }
        String podNames = notUpdatedPods.stream()
                .map(p -> p.getMetadata().getName())
                .collect(Collectors.joining(", "));

        LOG.debug("markPending Xp8Config: {} in {} {}", xp8Config.getMetadata().getName(),
                xp8Config.getMetadata().getNamespace(), podNames);

        K8sLogHelper.logEdit(clients.xp8Configs()
                .inNamespace(xp8Config.getMetadata().getNamespace())
                .withName(xp8Config.getMetadata().getName()), c -> {
                    Xp8ConfigStatus status = new Xp8ConfigStatus();
                    status.setState(Xp8ConfigStatus.State.PENDING);
                    status.setMessage("Not loaded: " + podNames);
                    c.setStatus(status);
                    return c;
                });
    }
}
