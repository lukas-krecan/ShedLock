/**
 * Copyright 2009 the original author or authors.
 *
 * <p>Licensed under the Apache License, Version 2.0 (the "License"); you may not use this file
 * except in compliance with the License. You may obtain a copy of the License at
 *
 * <p>http://www.apache.org/licenses/LICENSE-2.0
 *
 * <p>Unless required by applicable law or agreed to in writing, software distributed under the
 * License is distributed on an "AS IS" BASIS, WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either
 * express or implied. See the License for the specific language governing permissions and
 * limitations under the License.
 */
package net.javacrumbs.shedlock.spring.aop;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import java.util.Map;
import java.util.Optional;
import net.javacrumbs.shedlock.core.LockConfiguration;
import net.javacrumbs.shedlock.core.LockProvider;
import net.javacrumbs.shedlock.core.SimpleLock;
import net.javacrumbs.shedlock.spring.annotation.EnableSchedulerLock;
import net.javacrumbs.shedlock.spring.annotation.SchedulerLock;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.context.annotation.AnnotationConfigApplicationContext;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.core.env.MapPropertySource;

class LockNameExpressionInjectionTest {
    @Test
    void methodArgumentsRemainLiteralWhileAnnotationExpressionsAreResolved() {
        try (AnnotationConfigApplicationContext context = new AnnotationConfigApplicationContext(Config.class)) {
            LockProvider provider = context.getBean(LockProvider.class);
            when(provider.lock(any())).thenReturn(Optional.of(mock(SimpleLock.class)));
            Job job = context.getBean(Job.class);

            String expression = "#{T(java.lang.System).getProperty('java.version')}";
            String placeholder = "${os.name}";
            job.run(expression);
            job.run(placeholder);
            job.run("tenant");
            job.runWithBean("tenant");

            ArgumentCaptor<LockConfiguration> captor = ArgumentCaptor.forClass(LockConfiguration.class);
            verify(provider, times(4)).lock(captor.capture());
            String prefix = System.getProperty("os.name") + "-";
            assertThat(captor.getAllValues())
                    .extracting(LockConfiguration::getName)
                    .containsExactly(
                            prefix + expression, prefix + placeholder, prefix + "tenant", prefix + "trusted-tenant");
        }
    }

    @Test
    void expressionResultsRemainLiteralEvenWhenTheyContainExpressionSyntax() {
        try (AnnotationConfigApplicationContext context = new AnnotationConfigApplicationContext(Config.class)) {
            LockProvider provider = context.getBean(LockProvider.class);
            when(provider.lock(any())).thenReturn(Optional.of(mock(SimpleLock.class)));
            Job job = context.getBean(Job.class);

            job.property(new Request("#{T(java.lang.System).getProperty('java.version')}"));
            job.multipleArguments("${os.name}", "#{1 + 1}");
            job.wholeName("#{1 + 1}");
            job.generatedPlaceholder("ignored");
            job.generatedExpression("ignored");

            ArgumentCaptor<LockConfiguration> captor = ArgumentCaptor.forClass(LockConfiguration.class);
            verify(provider, times(5)).lock(captor.capture());
            assertThat(captor.getAllValues())
                    .extracting(LockConfiguration::getName)
                    .containsExactly(
                            "request-#{T(java.lang.System).getProperty('java.version')}",
                            "prefix-${os.name}-#{1 + 1}",
                            "#{1 + 1}",
                            "${os.name}",
                            "#{1 + 1}");
        }
    }

    @Test
    void resolvesBeanExpressionsFromPropertiesAndCallsMethodsInExpressions() {
        try (AnnotationConfigApplicationContext context = new AnnotationConfigApplicationContext()) {
            context.getEnvironment()
                    .getPropertySources()
                    .addFirst(new MapPropertySource(
                            "lockNameTest", Map.of("lock.name", "#{@nameSource}", "prefix", "job", "PREFIX", "other")));
            context.register(Config.class);
            context.refresh();

            LockProvider provider = context.getBean(LockProvider.class);
            when(provider.lock(any())).thenReturn(Optional.of(mock(SimpleLock.class)));
            Job job = context.getBean(Job.class);
            job.expressionFromProperty("ignored");
            job.placeholderInExpression("ignored");
            job.argumentMethod("acme");
            job.wholeName("${os.name}");

            ArgumentCaptor<LockConfiguration> captor = ArgumentCaptor.forClass(LockConfiguration.class);
            verify(provider, times(4)).lock(captor.capture());
            assertThat(captor.getAllValues())
                    .extracting(LockConfiguration::getName)
                    .containsExactly("trusted", "JOB", "job-ACME", "${os.name}");
        }
    }

    @Configuration
    @EnableSchedulerLock(defaultLockAtMostFor = "10s")
    static class Config {
        @Bean
        LockProvider lockProvider() {
            return mock(LockProvider.class);
        }

        @Bean
        Job job() {
            return new Job();
        }

        @Bean
        String nameSource() {
            return "trusted";
        }
    }

    static class Job {
        @SchedulerLock(name = "${os.name}-#{#p0}")
        public void run(String tenant) {}

        @SchedulerLock(name = "${os.name}-#{@nameSource}-#{#p0}")
        public void runWithBean(String tenant) {}

        @SchedulerLock(name = "${shedlock.test.prefix:prefix}-#{#p0}-#{#a1}")
        public void multipleArguments(String first, String second) {}

        @SchedulerLock(name = "request-#{#p0.id}")
        public void property(Request request) {}

        @SchedulerLock(name = "#{#p0}")
        public void wholeName(String name) {}

        @SchedulerLock(name = "#{'$' + '{os.name}'}")
        public void generatedPlaceholder(String ignored) {}

        @SchedulerLock(name = "#{'#{' + '1 + 1}'}")
        public void generatedExpression(String ignored) {}

        @SchedulerLock(name = "${lock.name}")
        public void expressionFromProperty(String ignored) {}

        @SchedulerLock(name = "#{'${prefix}'.toUpperCase()}")
        public void placeholderInExpression(String ignored) {}

        @SchedulerLock(name = "job-#{#p0.toUpperCase()}")
        public void argumentMethod(String tenant) {}
    }

    record Request(String id) {}
}
