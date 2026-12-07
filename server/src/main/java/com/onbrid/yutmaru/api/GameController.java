package com.onbrid.yutmaru.api;

import com.onbrid.yutmaru.api.GameModels.*;
import jakarta.validation.Valid;
import org.springframework.http.HttpStatus;
import org.springframework.web.bind.MethodArgumentNotValidException;
import org.springframework.http.converter.HttpMessageNotReadableException;
import org.springframework.web.bind.annotation.*;
import jakarta.servlet.http.HttpServletRequest;
import org.springframework.web.server.ResponseStatusException;
import java.util.Map;
import java.util.NoSuchElementException;

@RestController @RequestMapping("/api/games")
public class GameController {
    private final GameService service;
    public GameController(GameService service) { this.service=service; }
    @PostMapping public GameState create(@Valid @RequestBody CreateGameRequest request,
            @RequestHeader("X-Yutmaru-Device-Id") String deviceId) { return service.create(request,deviceId); }
    @GetMapping("/{id}") public GameState get(@PathVariable String id,
            @RequestHeader("X-Yutmaru-Device-Id") String deviceId) { return service.get(id,deviceId); }
    @PostMapping("/{id}/join") public GameState join(@PathVariable String id,@Valid @RequestBody JoinGameRequest request,
            @RequestHeader("X-Yutmaru-Device-Id") String deviceId) { return service.join(id,deviceId,request); }
    @PutMapping("/{id}/devices/{deviceId}/assignment") public GameState assignDevice(@PathVariable String id,
            @PathVariable String deviceId, @RequestHeader("X-Yutmaru-Device-Id") String callerDeviceId,
            @RequestBody(required=false) DeviceAssignmentRequest assignment) {
        return service.assignDevice(id,deviceId,callerDeviceId,assignment);
    }
    @PostMapping("/{id}/throws") public Object roll(@PathVariable String id,
            @RequestHeader("X-Yutmaru-Device-Id") String deviceId,
            @RequestHeader(value="Idempotency-Key",required=false) String key,
            @RequestHeader(value="If-Match",required=false) String ifMatch) {
        return service.commandRoll(id,deviceId,GameCommandHeaders.parse(key,ifMatch));
    }
    @PostMapping("/{id}/result") public Object select(@PathVariable String id,@Valid @RequestBody SelectResultRequest request,
            @RequestHeader("X-Yutmaru-Device-Id") String deviceId,
            @RequestHeader(value="Idempotency-Key",required=false) String key,
            @RequestHeader(value="If-Match",required=false) String ifMatch) {
        return service.commandSelect(id,deviceId,request.result(),GameCommandHeaders.parse(key,ifMatch));
    }
    @GetMapping("/{id}/moves") public Object moves(@PathVariable String id,@RequestParam String result) { return service.moves(id,result); }
    @PostMapping("/{id}/moves") public Object move(@PathVariable String id,@Valid @RequestBody MoveRequest request,
            @RequestHeader("X-Yutmaru-Device-Id") String deviceId,
            @RequestHeader(value="Idempotency-Key",required=false) String key,
            @RequestHeader(value="If-Match",required=false) String ifMatch) {
        return service.commandMove(id,deviceId,request,GameCommandHeaders.parse(key,ifMatch));
    }
    @ExceptionHandler(GameCommandConflictException.class) @ResponseStatus(HttpStatus.CONFLICT)
    public Map<String,Object> commandConflict(GameCommandConflictException ex,
            HttpServletRequest request) {
        String deviceId=request.getHeader("X-Yutmaru-Device-Id");
        return Map.of("error",ex.getMessage(),"currentVersion",ex.currentVersion(),
                "game",service.stateForDevice(ex.game(),deviceId));
    }
    @ExceptionHandler(DeviceAuthorizationException.class) @ResponseStatus(HttpStatus.FORBIDDEN)
    public Map<String,String> forbidden(DeviceAuthorizationException ex) { return Map.of("error",ex.getMessage()); }
    @ExceptionHandler(LobbyJoinConflictException.class) @ResponseStatus(HttpStatus.CONFLICT)
    public Map<String,String> lobbyConflict(LobbyJoinConflictException ex) { return Map.of("error",ex.getMessage()); }
    @ExceptionHandler(IllegalArgumentException.class) @ResponseStatus(HttpStatus.BAD_REQUEST)
    public Map<String,String> badRequest(IllegalArgumentException ex) { return Map.of("error","Invalid game command"); }
    @ExceptionHandler(IllegalStateException.class) @ResponseStatus(HttpStatus.BAD_REQUEST)
    public Map<String,String> invalidState(IllegalStateException ex) { return Map.of("error","Command not allowed in the current game state"); }
    @ExceptionHandler(MethodArgumentNotValidException.class) @ResponseStatus(HttpStatus.BAD_REQUEST)
    public Map<String,String> invalidRequest(MethodArgumentNotValidException ex) { return Map.of("error","Invalid game command"); }
    @ExceptionHandler(HttpMessageNotReadableException.class) @ResponseStatus(HttpStatus.BAD_REQUEST)
    public Map<String,String> unreadableRequest(HttpMessageNotReadableException ex) { return Map.of("error","Invalid game command"); }
    @ExceptionHandler(NoSuchElementException.class) @ResponseStatus(HttpStatus.NOT_FOUND)
    public Map<String,String> notFound(NoSuchElementException ex) { return Map.of("error","Game not found"); }
}
