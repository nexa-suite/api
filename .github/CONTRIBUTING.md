# Desarrollo

Trabajar en cambios coherentes y verificar el área afectada antes de guardar un
commit. Los commits son locales; publicar requiere una instrucción explícita.
Usar `tipo(área): descripción`, con autoría real e identidad Git configurada.

Preservar módulos por contexto y dependencias hacia el dominio. Exponer contratos
estrechos de aplicación; no importar persistencia o agregados internos de otro
contexto ni transferir autoridad de negocio a los clientes. Evitar abstracciones
genéricas sin uso demostrado. Las migraciones existentes son inmutables.

```sh
./mvnw test
./mvnw clean package
```

Los cambios de contratos requieren revisar compatibilidad OpenAPI. Los cambios
de persistencia y seguridad requieren las integraciones aplicables de la CI.
Nunca versionar `.env.local`, claves, tokens ni datos de clientes.

La versión de trabajo figura en [pom.xml](../pom.xml). Una release requiere una decisión explícita
del propietario y sus verificaciones; `1.0.0` queda reservada para la estabilidad
del conjunto de aplicaciones. Las firmas existentes siguen siendo una condición
del flujo automatizado de etiquetas; no modificar la identidad o firma local.
