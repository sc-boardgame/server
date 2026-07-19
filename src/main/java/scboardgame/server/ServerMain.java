package scboardgame.server;

/**
 * Entry point. Wires a {@code GameHost} to an HTTP server and starts listening
 * (architecture.md §3). At S0 this only proves the project compiles and runs against the
 * composite-built engine; the real wiring lands in later phases.
 */
public final class ServerMain {

    private ServerMain() {
    }

    public static void main(String[] args) {
        System.out.println("sc-board-game-server: scaffolding OK (S0)");
    }
}
