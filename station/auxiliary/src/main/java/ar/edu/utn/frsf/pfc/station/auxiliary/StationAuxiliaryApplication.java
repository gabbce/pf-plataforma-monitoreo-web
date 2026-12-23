package ar.edu.utn.frsf.pfc.station.auxiliary;

import java.nio.file.Path;

import org.springframework.boot.SpringApplication;
import org.springframework.boot.WebApplicationType;
import org.springframework.boot.autoconfigure.SpringBootApplication;
import org.springframework.boot.builder.SpringApplicationBuilder;

@SpringBootApplication
public class StationAuxiliaryApplication {

	public static void main(String[] args) throws Exception {
		if (args.length > 0 && (args[0].equals("send-pending") || args[0].equals("resend-run"))) {
			try (var context = new SpringApplicationBuilder(StationAuxiliaryApplication.class)
					.web(WebApplicationType.NONE).run(args);
					var platform = PlatformClient.from(context.getEnvironment())) {
				var env = context.getEnvironment();
				var sender = new RecordSender(context.getBean(StationStorage.class),
						new RecordsClient(platform)::post, RecordSender.Settings.from(env));
				var result = sender.send(env.getProperty("simulation.id"), args[0].equals("resend-run"));
				System.out.printf("confirmed=%d rejected=%d unanswered=%d%n",
						result.confirmed(), result.rejected(), result.unanswered());
				if (result.rejected() + result.unanswered() > 0) {
					throw new IllegalStateException("Incomplete record delivery");
				}
			}
			return;
		}
		if (SimulationCommands.matches(args)) {
			SimulationCommands.execute(args);
			return;
		}
		if (args.length > 0 && args[0].equals("provision-storage")) {
			if (args.length != 4) {
				throw new IllegalArgumentException("Usage: provision-storage <path> <instance> <producer>");
			}
			new SqliteDatabase(Path.of(args[1]), args[2], args[3]).provision();
			return;
		}
		if (args.length > 0 && (args[0].equals("prepare-configuration")
				|| args[0].equals("retry-configuration") || args[0].equals("configuration-status"))) {
			try (var context = new SpringApplicationBuilder(StationAuxiliaryApplication.class)
					.web(WebApplicationType.NONE).run(args)) {
				var configuration = context.getBean(StationConfiguration.class);
				if (!args[0].equals("configuration-status")) {
					try (var client = ConfigurationClient.from(context.getEnvironment())) {
						if (args[0].equals("prepare-configuration")) {
							configuration.prepare(client);
						} else {
							configuration.sendPending(client);
						}
					}
				}
				var storage = context.getBean(StationStorage.class);
				System.out.println("appliedConfigVersion=" + configuration.current()
						.map(MonitoringConfiguration::version).orElse("NONE")
						+ " pendingReports=" + storage.reports(true).size());
			}
			return;
		}
		SpringApplication.run(StationAuxiliaryApplication.class, args);
	}

}
